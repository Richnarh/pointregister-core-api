package com.pointregister.billing.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.billing.domain.*;
import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.factory.CrudService;
import com.pointregister.notification.application.NotificationService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Every morning, for each organisation with a sector: trial reminders and trial ends, renewal invoices
 * {@value BillingRules#INVOICE_DAYS_AHEAD} days ahead, the cycle rolling over (tiers down, cancellations, the interval),
 * collecting what is due (and the retries), lines moving to grace when an invoice goes unpaid and to read only when
 * the grace ends, then each sector's usage against its limits. Each organisation in its own transaction: one failing
 * does not stop the others, and a step done once is not done again the next run.
 */
@Component
public class RenewalJob {
    private static final Logger log = LoggerFactory.getLogger(RenewalJob.class);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

    private final CrudService cs;
    private final BillingCore core;
    private final SubscriptionService subscriptions;
    private final PriceBook book;
    private final AccessService access;
    private final NotificationService notices;
    private final TransactionTemplate tx;
    private final com.pointregister.audit.application.AuditService audit;
    private final BillingNotices billingNotices;

    RenewalJob(CrudService cs, BillingCore core, SubscriptionService subscriptions, PriceBook book, AccessService access,
               NotificationService notices, PlatformTransactionManager transactions, com.pointregister.audit.application.AuditService audit,
               BillingNotices billingNotices) {
        this.audit = audit;
        this.billingNotices = billingNotices;
        this.cs = cs;
        this.core = core;
        this.subscriptions = subscriptions;
        this.book = book;
        this.access = access;
        this.notices = notices;
        this.tx = new TransactionTemplate(transactions);
    }

    @Scheduled(cron = "0 0 6 * * *", zone = "Africa/Accra")
    void run() {
        runAll(AppTime.today());
    }

    /** Runs the day's billing for every organisation; returns how many were processed without error. */
    public int runAll(LocalDate today) {
        List<UUID> orgs = SystemContext.run(() -> tx.execute(s -> cs.sql("SELECT billing_orgs()").list(r -> (UUID) r.get(0))));
        int done = 0;
        for (UUID org : orgs == null ? List.<UUID>of() : orgs) {
            try {
                runFor(org, today);
                done++;
            } catch (RuntimeException e) {
                log.warn("Billing run failed for an organisation: {}", e.getClass().getSimpleName());
            }
        }
        return done;
    }

    /** The day's billing of one organisation, in its own transaction. */
    public void runFor(UUID org, LocalDate today) {
        SystemContext.run(() -> tx.execute(st -> {
            TenantSession.bind(cs.getEm(), org, null);
            day(org, today);
            return null;
        }));
    }

    private void day(UUID org, LocalDate today) {
        Subscription s = core.lock(org);
        List<SubscriptionItem> items = core.syncedItems(org, s);
        OffsetDateTime now = AppTime.now();

        // the cycle rolls over on its last day, first (a line billed today then joins the new cycle); not when its
        // renewal could not be made (a price missing): tried again tomorrow
        if (s.getPeriodEnd() != null && !s.getPeriodEnd().isAfter(today)) {
            if (renewalInvoice(org, s, items, today)) roll(org, s, items);
        }

        // trials: reminders, then the ones ended
        for (SubscriptionItem i : items) {
            if (i.getStatus() != SubscriptionItem.Status.TRIAL || i.getTrialEndsAt() == null) continue;
            LocalDate ends = i.getTrialEndsAt().atZoneSameInstant(AppTime.ZONE).toLocalDate();
            long left = ChronoUnit.DAYS.between(today, ends);
            if (!i.getTrialEndsAt().isAfter(now) || ends.isBefore(today)) {
                if (i.isCancelAtPeriodEnd()) core.setStatus(org, i, SubscriptionItem.Status.CANCELLED);
                else startBilling(org, s, items, i);
            } else if (BillingRules.TRIAL_REMINDER_DAYS.contains((int) left)) {
                tell(org, "BILLING_TRIAL_ENDING", "Trial ends " + (left == 1 ? "tomorrow" : "in " + left + " days") + ": " + core.sectorName(i.getSectorCode()),
                        "The " + core.sectorName(i.getSectorCode()) + " trial ends on " + DATE.format(ends) + ". Choose a tier and a payment method in Billing "
                                + "to keep using it; without one it becomes read only after the grace period.",
                        "BILLING_TRIAL:" + i.getId() + ":" + left);
            }
        }
        // active lines never billed (enabled without a trial, or before billing existed)
        for (SubscriptionItem i : items) {
            if (i.getStatus() == SubscriptionItem.Status.ACTIVE && i.getBilledFrom() == null) startBilling(org, s, items, i);
        }

        // the next renewal, made ahead (again, when a change since replaced it)
        if (s.getPeriodEnd() != null && s.getPeriodEnd().isAfter(today)
                && ChronoUnit.DAYS.between(today, s.getPeriodEnd()) <= BillingRules.INVOICE_DAYS_AHEAD) {
            renewalInvoice(org, s, items, today);
        }

        // collect what is due today and the retries
        for (Invoice inv : Invoice.query(cs.getEm()).where(Invoice._organisationId, org).andWhere(Invoice._status, Invoice.Status.OPEN)
                .andWhereIsNull(Invoice._deletedAt).list()) {
            // a manual invoice (one-off charges) is paid from Billing, never charged to a saved card
            if (inv.getKind() == Invoice.Kind.MANUAL) continue;
            boolean firstTry = inv.getAttempts() == 0 && !inv.getDueOn().isAfter(today);
            boolean retry = inv.getNextAttemptOn() != null && !inv.getNextAttemptOn().isAfter(today) && inv.getAttempts() > 0;
            if (firstTry || retry) core.collect(org, s, inv);
        }

        // unpaid past its due date: its lines go into grace
        int grace = book.graceDays();
        for (Invoice inv : Invoice.query(cs.getEm()).where(Invoice._organisationId, org).andWhere(Invoice._status, Invoice.Status.OPEN)
                .andWhereIsNull(Invoice._deletedAt).list()) {
            if (!inv.getDueOn().isBefore(today)) continue;
            Set<UUID> lineItems = new HashSet<>();
            for (InvoiceLine l : InvoiceLine.query(cs.getEm()).where(InvoiceLine._invoiceId, inv.getId()).andWhereIsNull(InvoiceLine._deletedAt).list()) {
                if (l.getSubscriptionItemId() != null && l.getAmount().signum() > 0) lineItems.add(l.getSubscriptionItemId());
            }
            for (SubscriptionItem i : items) {
                if (lineItems.contains(i.getId()) && i.getStatus() == SubscriptionItem.Status.ACTIVE) {
                    i.setGraceEndsOn(inv.getDueOn().plusDays(grace));
                    core.setStatus(org, i, SubscriptionItem.Status.GRACE);
                    tell(org, "BILLING_GRACE", "Payment overdue: " + core.sectorName(i.getSectorCode()),
                            "Invoice " + inv.getNumber() + " (" + inv.getCurrency() + " " + inv.getAmountDue().toPlainString() + ") was due on "
                                    + DATE.format(inv.getDueOn()) + ". Pay it by " + DATE.format(i.getGraceEndsOn()) + ", or "
                                    + core.sectorName(i.getSectorCode()) + " becomes read only.",
                            "BILLING_GRACE:" + i.getId() + ":" + inv.getId());
                }
            }
        }
        // the grace over: read only
        for (SubscriptionItem i : items) {
            if (i.getStatus() == SubscriptionItem.Status.GRACE && i.getGraceEndsOn() != null && !i.getGraceEndsOn().isAfter(today)) {
                core.setStatus(org, i, SubscriptionItem.Status.READ_ONLY);
                tell(org, "BILLING_READ_ONLY", core.sectorName(i.getSectorCode()) + " is now read only",
                        "The grace period ended without payment. Its assets can still be seen and exported; pay the open invoice in Billing to "
                                + "use it again.", "BILLING_READ_ONLY:" + i.getId() + ":" + today);
            }
        }
        manualReminders(org, today);
        agreements(org, today);
        couponEnding(org, s, today);
        cs.save(s);
        usage(org, items, today);
    }

    /**
     * An unpaid manual invoice is never a reason for read only: its owner is reminded
     * {@link BillingRules#MANUAL_REMINDER_DAYS} days after its due date.
     */
    private void manualReminders(UUID org, LocalDate today) {
        for (Invoice inv : Invoice.query(cs.getEm()).where(Invoice._organisationId, org).andWhere(Invoice._status, Invoice.Status.OPEN)
                .andWhere(Invoice._kind, Invoice.Kind.MANUAL).andWhereIsNull(Invoice._deletedAt).list()) {
            long late = ChronoUnit.DAYS.between(inv.getDueOn(), today);
            Integer step = BillingRules.MANUAL_REMINDER_DAYS.stream().filter(d -> late >= d).max(Integer::compare).orElse(null);
            if (step == null) continue;
            tell(org, "BILLING_INVOICE_OVERDUE", "Invoice " + inv.getNumber() + " is overdue",
                    "Invoice " + inv.getNumber() + " (" + inv.getCurrency() + " " + inv.getAmountDue().toPlainString() + ") was due on "
                            + DATE.format(inv.getDueOn()) + ". Pay it in Billing, or contact us if something is wrong with it.",
                    "BILLING_INVOICE_OVERDUE:" + inv.getId() + ":" + step, inv.getId());
        }
    }

    /** Agreed prices: the owner is told 30 and 7 days before one ends; the day after it ends is audited. */
    private void agreements(UUID org, LocalDate today) {
        for (PriceAgreement a : PriceAgreement.query(cs.getEm()).where(PriceAgreement._organisationId, org).andWhereIsNotNull(PriceAgreement._endsOn)
                .andWhereIsNull(PriceAgreement._deletedAt).list()) {
            long left = ChronoUnit.DAYS.between(today, a.getEndsOn());
            if (left == -1) {
                // one ended early was audited by the platform when it was ended
                if (a.getEndedEarlyAt() == null) audit.record(org, null, "PRICE_AGREEMENT_ENDED", "price_agreement", a.getId(),
                        Map.of("endsOn", a.getEndsOn().toString(), "tier", a.getTierCode()));
                continue;
            }
            if (left < 0 || a.getEndedEarlyAt() != null) continue;
            Integer step = BillingRules.AGREEMENT_ENDING_DAYS.stream().filter(d -> left <= d).min(Integer::compare).orElse(null);
            if (step == null) continue;
            String what = core.tier(a.getTierCode()).name() + (a.getSectorCode() == null ? "" : " for " + core.sectorName(a.getSectorCode()));
            tell(org, "PRICE_AGREEMENT_ENDING", "Your agreed price ends " + (left == 0 ? "today" : "in " + left + " days"),
                    "The agreed price for " + what + (a.getReference() == null ? "" : " (ref " + a.getReference() + ")") + " ends on "
                            + DATE.format(a.getEndsOn()) + ". After it the list price applies from the next renewal. Talk to sales to renew it.",
                    "PRICE_AGREEMENT_ENDING:" + a.getId() + ":" + step);
        }
    }

    /** A repeating coupon: the owner is told {@value BillingRules#COUPON_ENDING_DAYS} days before the full price applies. */
    private void couponEnding(UUID org, Subscription s, LocalDate today) {
        PriceBook.Coupon c = s.getCouponId() == null ? null : book.coupon(s.getCouponId()).orElse(null);
        LocalDate fullFrom = core.couponFullPriceFrom(org, s);
        if (c == null || fullFrom == null) return;
        long left = ChronoUnit.DAYS.between(today, fullFrom);
        if (left < 0 || left > BillingRules.COUPON_ENDING_DAYS) return;
        tell(org, "COUPON_ENDING", "Your " + c.code() + " discount ends soon",
                "The " + (c.description() == null ? c.code() : c.description()) + " discount covers the renewals up to " + DATE.format(fullFrom)
                        + ". From then the full price applies.", "COUPON_ENDING:" + c.id() + ":" + fullFrom);
    }

    /** Bills a line from today; a sector with no price set yet stays as it is (tried again tomorrow). */
    private void startBilling(UUID org, Subscription s, List<SubscriptionItem> items, SubscriptionItem i) {
        try {
            subscriptions.startBilling(org, s, items, i);
        } catch (com.pointregister.exception.ApiError e) {
            log.warn("A sector line was not billed: {}", e.getMessage());
        }
    }

    /** The RENEWAL invoice of the cycle starting at the current period's end, once. */
    /** Whether the renewal is made (now or before; a void by the platform counts, one replaced after a change does not). */
    private boolean renewalInvoice(UUID org, Subscription s, List<SubscriptionItem> items, LocalDate today) {
        LocalDate from = s.getPeriodEnd();
        boolean made = Invoice.query(cs.getEm()).where(Invoice._organisationId, org).andWhere(Invoice._kind, Invoice.Kind.RENEWAL)
                .andWhere(Invoice._periodStart, from).andWhereIsNull(Invoice._deletedAt).list().stream()
                .anyMatch(i -> i.getStatus() != Invoice.Status.VOID || !BillingCore.REPLACED.equals(i.getVoidReason()));
        if (made) return true;
        List<BillingRules.LineDraft> drafts;
        try {
            drafts = subscriptions.renewalDrafts(s, items);
        } catch (com.pointregister.exception.ApiError e) {
            log.warn("Renewal invoice not made: {}", e.getMessage());
            return false;
        }
        Subscription.Interval interval = s.getNextInterval() != null ? s.getNextInterval() : s.getBillingInterval();
        Invoice inv = core.issue(org, s, Invoice.Kind.RENEWAL, from, BillingRules.periodEnd(from, interval), interval, drafts,
                BillingCore.dueOn(s, from));
        if (inv != null) {
            tell(org, "BILLING_INVOICE", "Invoice " + inv.getNumber() + " issued",
                    "Your subscription renews on " + DATE.format(from) + ": " + inv.getCurrency() + " " + inv.getAmountDue().toPlainString()
                            + (s.getPaymentMethod() == Subscription.Method.BANK_TRANSFER ? ", due by " + DATE.format(inv.getDueOn()) + " by bank transfer."
                            : s.getPaymentMethod() == Subscription.Method.PAYSTACK ? ", charged on that day." : ". Choose a payment method in Billing."),
                    "BILLING_INVOICE:" + inv.getId());
        }
        return true;
    }

    /** The cycle rolls: the next interval and tiers take effect, and the lines cancelled at its end close. */
    private void roll(UUID org, Subscription s, List<SubscriptionItem> items) {
        Subscription.Interval interval = s.getNextInterval() != null ? s.getNextInterval() : s.getBillingInterval();
        for (SubscriptionItem i : items) {
            if (i.isCancelAtPeriodEnd() && i.getStatus() != SubscriptionItem.Status.TRIAL) {
                core.setStatus(org, i, SubscriptionItem.Status.CANCELLED);
            } else if (i.getNextTierCode() != null) {
                i.setTierCode(i.getNextTierCode());
                i.setNextTierCode(null);
                cs.save(i);
            }
        }
        core.convertCouponCycles(s, s.getBillingInterval(), interval);
        s.setBillingInterval(interval);
        s.setNextInterval(null);
        boolean anyPaid = items.stream().anyMatch(i -> BillingCore.billed(i) && !core.tier(i.getTierCode()).free());
        if (anyPaid) {
            LocalDate start = s.getPeriodEnd();
            s.setPeriodStart(start);
            s.setPeriodEnd(BillingRules.periodEnd(start, interval));
        } else {
            s.setPeriodStart(null);
            s.setPeriodEnd(null);
        }
        cs.save(s);
    }

    /** The day's usage of each sector, kept, and a warning at {@value BillingRules#WARN_PERCENT}% of a limit (once per limit and cycle). */
    private void usage(UUID org, List<SubscriptionItem> items, LocalDate today) {
        Map<String, BillingCore.Usage> usage = core.usage(org);
        Subscription s = core.find(org);
        String cycle = s == null || s.getPeriodStart() == null ? String.valueOf(today.getYear()) + "-" + today.getMonthValue() : s.getPeriodStart().toString();
        for (SubscriptionItem i : items) {
            if (i.getStatus() == SubscriptionItem.Status.CANCELLED) continue;
            PriceBook.Tier limits = core.limitsOf(i);
            BillingCore.Usage u = usage.getOrDefault(i.getSectorCode(), new BillingCore.Usage(i.getSectorCode(), 0, 0));
            cs.sql("""
                            INSERT INTO usage_snapshot (id, organisation_id, sector_code, taken_on, assets, storage_bytes, tier_code, asset_limit,
                                                        storage_mb, created_at)
                            VALUES (:id, :org, :sector, :day, :assets, :bytes, :tier, :limit, :mb, now())
                            ON CONFLICT (organisation_id, sector_code, taken_on)
                            DO UPDATE SET assets = EXCLUDED.assets, storage_bytes = EXCLUDED.storage_bytes, tier_code = EXCLUDED.tier_code,
                                          asset_limit = EXCLUDED.asset_limit, storage_mb = EXCLUDED.storage_mb, updated_at = now()""")
                    .param("id", JavaUtils.genId()).param("org", org).param("sector", i.getSectorCode()).param("day", today)
                    .param("assets", (int) u.assets()).param("bytes", u.storageBytes()).param("tier", limits.code())
                    .param("limit", limits.assetLimit()).param("mb", limits.storageMb()).update();
            Long assetLimit = limits.assetLimit() == null ? null : (long) limits.assetLimit();
            if (BillingRules.nearLimit(u.assets(), assetLimit)) {
                tell(org, "BILLING_LIMIT", core.sectorName(i.getSectorCode()) + ": " + u.assets() + " of " + assetLimit + " assets",
                        "The sector is close to its " + limits.name() + " limit. At the limit new assets can't be added; move to a higher tier in Billing.",
                        "BILLING_LIMIT:" + i.getId() + ":ASSETS:" + cycle);
            }
            if (BillingRules.nearLimit(u.storageBytes(), limits.storageBytes())) {
                tell(org, "BILLING_LIMIT", core.sectorName(i.getSectorCode()) + ": storage nearly full",
                        "The sector's files use " + (u.storageBytes() / (1024 * 1024)) + " MB of " + limits.storageMb() + " MB. At the limit no more "
                                + "files can be added; move to a higher tier in Billing.", "BILLING_LIMIT:" + i.getId() + ":STORAGE:" + cycle);
            }
        }
    }

    private void tell(UUID org, String type, String title, String body, String once, UUID invoiceId) {
        billingNotices.tell(org, type, title, body, once, invoiceId);
    }

    private void tell(UUID org, String type, String title, String body, String once) {
        List<UUID> to = access.recipients(org, "BILLING_MANAGE", List.of(), List.of(), List.of()).stream()
                .map(AccessService.Recipient::membershipId).toList();
        if (to.isEmpty()) return;
        notices.publish(NotificationService.Event.of(type, org, to, title, body).about("subscription", core.find(org) == null ? null : core.find(org).getId(), "/settings/billing").once(once));
    }
}
