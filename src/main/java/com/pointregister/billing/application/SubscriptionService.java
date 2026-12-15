package com.pointregister.billing.application;

import com.pointregister.billing.domain.*;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * The organisation's subscription: its sector lines, tiers, interval, payment method, billing details and coupon,
 * what a change would cost, and the price list. A tier up is billed at once for the rest of the cycle (less the unused
 * part of the old tier); a tier down waits for the renewal.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class SubscriptionService {
    private final CrudService cs;
    private final BillingCore core;
    private final PriceBook book;
    private final com.pointregister.audit.application.AuditService audit;

    SubscriptionService(CrudService cs, BillingCore core, PriceBook book, com.pointregister.audit.application.AuditService audit) {
        this.audit = audit;
        this.cs = cs;
        this.core = core;
        this.book = book;
    }

    // ---- views

    /**
     * {@code cyclesLeft} of {@code totalCycles} (a repeating coupon; months, or years on a yearly plan);
     * {@code fullPriceFrom}: the first renewal at the full price after it.
     */
    public record CouponView(String code, String description, BigDecimal percentOff, BigDecimal amountOff, String currency, String duration,
                             Integer cyclesLeft, Integer totalCycles, LocalDate fullPriceFrom, boolean used) {
    }

    /**
     * A sector's line. {@code cyclePrice}: its price for a whole cycle at the current interval (null when no price is
     * set); {@code discountPercent}: its multi-sector discount now; the limits are the trial's while on trial.
     * {@code assetGraceLimit}: the most assets the sector may hold (the limit plus the grace, 550 on Starter); past
     * {@code assetLimit} the owner sees "over your limit, X of Y; upgrade to keep adding after {@code assetGraceLimit}".
     * {@code agreement}: the agreed price in force, or null.
     */
    public record LineView(String sectorCode, String sectorName, String tierCode, String tierName, SubscriptionItem.Status status,
                           OffsetDateTime trialEndsAt, Long trialDaysLeft, LocalDate graceEndsOn, boolean cancelAtPeriodEnd, String nextTierCode,
                           LocalDate billedFrom, BigDecimal cyclePrice, BigDecimal discountPercent, long assets, Integer assetLimit,
                           long storageBytes, Long storageLimitBytes, boolean nearLimit, boolean atAssetLimit, boolean atStorageLimit, long version,
                           AgreementView agreement, Long assetGraceLimit) {
    }

    public record PricedLineView(String sectorCode, String tierCode, String description, LocalDate periodStart, LocalDate periodEnd,
                                 BigDecimal listAmount, int days, int periodDays, BigDecimal discountPercent, BigDecimal discount,
                                 BigDecimal couponDiscount, BigDecimal amount) {
    }

    public record TaxView(String name, BigDecimal rate, BigDecimal amount) {
    }

    /**
     * An invoice not made yet: the next renewal, or what a change costs. {@code effective}: NOW or AT_RENEWAL. Every
     * {@code periodEnd} is exclusive (the cycle's next day): show the day before it.
     */
    public record Preview(String effective, LocalDate on, String currency, List<PricedLineView> lines, BigDecimal subtotal, BigDecimal discountTotal,
                          BigDecimal couponTotal, List<TaxView> taxes, BigDecimal taxTotal, BigDecimal total, BigDecimal creditApplied,
                          BigDecimal amountDue) {
    }

    /** {@code invoiceId}: on a change's answer, the invoice it made (a proration, a new cycle); absent otherwise. */
    public record BillingView(UUID id, Subscription.Interval interval, Subscription.Interval nextInterval, String currency, LocalDate periodStart,
                              LocalDate periodEnd, Subscription.Method paymentMethod, String billingName, String billingAddress, String tin,
                              String billingEmail, BigDecimal creditBalance, CouponView coupon, List<LineView> lines, Preview nextInvoice,
                              int openInvoices, BigDecimal amountOverdue, long version, UUID invoiceId, BigDecimal amountOverdueRecurring) {
    }

    /**
     * {@code quoted}: sold by quote (Enterprise), shown as "From {@code fromAmount} a month" with Talk to sales;
     * {@code fromAmount}: its lowest monthly price in GHS (null when none is set or the tier is not quoted).
     */
    public record TierView(String code, String name, Integer assetLimit, long storageMb, List<String> sectorCodes, boolean free,
                           int apiKeyLimit, int webhookEndpointLimit, int apiRateLimit, boolean quoted, BigDecimal fromAmount) {
    }

    /** The organisation's agreed price for a line: shown as "Agreed price, ref ORD-..., until ..." ({@code endsOn} null: open). */
    public record AgreementView(UUID id, BigDecimal amount, String currency, Subscription.Interval interval, String reference, LocalDate startsOn,
                                LocalDate endsOn, boolean allowDiscounts) {
    }

    public record PriceView(String sectorCode, String sectorName, String tierCode, Subscription.Interval interval, BigDecimal amount, String currency) {
    }

    public record PriceList(List<TierView> tiers, List<PriceView> prices, List<BigDecimal> discountSteps, String trialTier, int graceDays) {
    }

    // ---- reading

    /** {@code GET /prices} (public): the tiers, the prices in force and the multi-sector discount steps. */
    public PriceList prices() {
        Map<String, String> names = new HashMap<>();
        cs.sql("SELECT code, name FROM sector").list(r -> names.put(r.getString(0), r.getString(1)));
        List<TierView> tiers = book.tiers().stream().filter(PriceBook.Tier::active)
                .map(t -> new TierView(t.code(), t.name(), t.assetLimit(), t.storageMb(), t.sectorCodes(), t.free(), t.apiKeyLimit(),
                        t.webhookEndpointLimit(), t.apiRateLimit(), t.quoted(), t.quoted() ? book.fromAmount(t.code(), "GHS") : null)).toList();
        List<PriceView> prices = book.prices().stream()
                .map(p -> new PriceView(p.sectorCode(), names.getOrDefault(p.sectorCode(), p.sectorCode()), p.tierCode(), p.interval(), p.amount(),
                        p.currency())).toList();
        return new PriceList(tiers, prices, book.discountSteps(), BillingRules.TRIAL_TIER, book.graceDays());
    }

    /** {@code GET /billing}: the subscription, its lines with their usage, the next invoice and what is overdue. */
    public BillingView get(UUID org) {
        Subscription s = core.find(org);
        if (s == null) {
            // no sector enabled yet: nothing is billed
            s = new Subscription();
            s.setBillingInterval(Subscription.Interval.MONTHLY);
            s.setCurrency("GHS");
            s.setCreditBalance(BigDecimal.ZERO.setScale(2));
        }
        List<SubscriptionItem> items = s.getId() == null ? List.of() : core.items(org);
        return view(org, s, items);
    }

    BillingView view(UUID org, Subscription s, List<SubscriptionItem> items) {
        return view(org, s, items, null);
    }

    /** {@code invoiceId}: the invoice the change just made (a proration, a new cycle), for the client to link to. */
    BillingView view(UUID org, Subscription s, List<SubscriptionItem> items, Invoice made) {
        UUID invoiceId = made == null ? null : made.getId();
        Map<String, BillingCore.Usage> usage = core.usage(org);
        Map<String, Integer> ranks = core.ranks(s, items, Set.of(), Map.of(), s.getBillingInterval());
        int graceShare = book.assetGracePercent();
        List<LineView> lines = new ArrayList<>();
        for (SubscriptionItem i : items) {
            PriceBook.Tier tier = core.tier(i.getTierCode());
            PriceBook.Tier limits = core.limitsOf(i);
            BillingCore.Usage u = usage.getOrDefault(i.getSectorCode(), new BillingCore.Usage(i.getSectorCode(), 0, 0));
            com.pointregister.billing.domain.PriceAgreement agreed = core.agreement(org, i.getSectorCode(), tier.code(), s.getBillingInterval(),
                    s.getCurrency(), AppTime.today());
            BigDecimal price = tier.free() ? BigDecimal.ZERO.setScale(2) : agreed != null ? BillingRules.money(agreed.getAmount())
                    : book.price(i.getSectorCode(), tier.code(), s.getBillingInterval(), s.getCurrency()).map(PriceBook.Price::amount).orElse(null);
            AgreementView av = agreed == null ? null : new AgreementView(agreed.getId(), BillingRules.money(agreed.getAmount()), agreed.getCurrency(),
                    agreed.getBillingInterval(), agreed.getReference(), agreed.getStartsOn(), agreed.getEndsOn(), agreed.isAllowDiscounts());
            Long limitAssets = limits.assetLimit() == null ? null : (long) limits.assetLimit();
            Long trialLeft = i.getStatus() == SubscriptionItem.Status.TRIAL && i.getTrialEndsAt() != null
                    ? Math.max(0, ChronoUnit.DAYS.between(AppTime.today(), i.getTrialEndsAt().atZoneSameInstant(AppTime.ZONE).toLocalDate())) : null;
            lines.add(new LineView(i.getSectorCode(), core.sectorName(i.getSectorCode()), tier.code(), tier.name(), i.getStatus(), i.getTrialEndsAt(),
                    trialLeft, i.getGraceEndsOn(), i.isCancelAtPeriodEnd(), i.getNextTierCode(), i.getBilledFrom(), price,
                    core.discountFor(ranks, i.getSectorCode()), u.assets(), limits.assetLimit(), u.storageBytes(), limits.storageBytes(),
                    BillingRules.nearLimit(u.assets(), limitAssets) || BillingRules.nearLimit(u.storageBytes(), limits.storageBytes()),
                    BillingRules.atLimit(u.assets(), limitAssets), BillingRules.atLimit(u.storageBytes(), limits.storageBytes()), i.getVersion(), av,
                    limits.assetLimit() == null ? null : BillingRules.assetCeiling(limits.assetLimit(), graceShare)));
        }
        Preview next = null;
        if (s.getPeriodEnd() != null) {
            try {
                List<BillingRules.LineDraft> drafts = renewalDrafts(s, items);
                if (!drafts.isEmpty()) next = preview(s, Invoice.Kind.RENEWAL, "AT_RENEWAL", s.getPeriodEnd(), drafts);
            } catch (ApiError e) {
                // a price not set yet: no preview
            }
        }
        int open = 0;
        BigDecimal overdue = BigDecimal.ZERO.setScale(2);
        BigDecimal overdueRecurring = BigDecimal.ZERO.setScale(2);
        if (s.getId() != null) {
            for (Invoice inv : Invoice.query(cs.getEm()).where(Invoice._organisationId, org).andWhere(Invoice._status, Invoice.Status.OPEN)
                    .andWhereIsNull(Invoice._deletedAt).list()) {
                open++;
                if (inv.getDueOn().isBefore(AppTime.today())) {
                    overdue = overdue.add(inv.getAmountDue());
                    // a manual invoice (one-off charges) never leads to read only
                    if (inv.getKind() != Invoice.Kind.MANUAL) overdueRecurring = overdueRecurring.add(inv.getAmountDue());
                }
            }
        }
        PriceBook.Coupon c = core.coupon(s);
        CouponView cv = c == null ? null : new CouponView(c.code(), c.description(), c.percentOff(), c.amountOff(), c.currency(), c.duration(),
                s.getCouponCyclesLeft(), BillingRules.couponCycles(c.durationCycles(), s.getBillingInterval()),
                s.getId() == null ? null : core.couponFullPriceFrom(org, s), s.getId() != null && couponUsed(org, s, s.getCouponId()));
        return new BillingView(s.getId(), s.getBillingInterval(), s.getNextInterval(), s.getCurrency(), s.getPeriodStart(), s.getPeriodEnd(),
                s.getPaymentMethod(), s.getBillingName(), s.getBillingAddress(), s.getTin(), s.getBillingEmail(), s.getCreditBalance(), cv, lines,
                next, open, overdue, s.getVersion(), invoiceId, overdueRecurring);
    }

    /** The lines of the next cycle's renewal invoice: billed lines not cancelled, at their next tier and interval. */
    public List<BillingRules.LineDraft> renewalDrafts(Subscription s, List<SubscriptionItem> items) {
        Subscription.Interval interval = s.getNextInterval() != null ? s.getNextInterval() : s.getBillingInterval();
        LocalDate from = s.getPeriodEnd();
        LocalDate to = BillingRules.periodEnd(from, interval);
        List<SubscriptionItem> next = items.stream().filter(i -> BillingCore.billed(i) && !i.isCancelAtPeriodEnd()).toList();
        Map<String, String> tiers = new HashMap<>();
        for (SubscriptionItem i : next) if (i.getNextTierCode() != null) tiers.put(i.getSectorCode(), i.getNextTierCode());
        Map<String, Integer> ranks = core.ranks(s, next, Set.of(), tiers, interval);
        List<BillingRules.LineDraft> drafts = new ArrayList<>();
        for (SubscriptionItem i : next) {
            String tier = tiers.getOrDefault(i.getSectorCode(), i.getTierCode());
            if (core.tier(tier).free()) continue;
            drafts.add(core.draft(s, i, tier, interval, from, to, from, to, core.discountFor(ranks, i.getSectorCode()), false));
        }
        return drafts;
    }

    Preview preview(Subscription s, Invoice.Kind kind, String effective, LocalDate on, List<BillingRules.LineDraft> drafts) {
        BillingRules.Priced p = core.preview(s, kind, drafts);
        return new Preview(effective, on, s.getCurrency(), p.lines().stream().map(SubscriptionService::line).toList(), p.subtotal(),
                p.discountTotal(), p.couponTotal(), p.taxes().stream().map(t -> new TaxView(t.name(), t.rate(), t.amount())).toList(),
                p.taxTotal(), p.total(), p.creditApplied(), p.amountDue());
    }

    private static PricedLineView line(BillingRules.PricedLine l) {
        return new PricedLineView(l.draft().sectorCode(), l.draft().tierCode(), l.draft().description(), l.draft().from(), l.draft().to(),
                l.listAmount(), l.draft().days(), l.draft().periodDays(), l.draft().discountPercent(), l.discount(), l.couponDiscount(), l.amount());
    }

    /**
     * {@code GET /billing/quote?sector=&tier=}: what moving the sector to the tier would cost. A tier up is billed now
     * for the rest of the cycle; a tier down (or any change on trial) costs nothing now. 400 {@code TIER_UNKNOWN},
     * {@code TIER_NOT_OPEN}; 404 {@code SECTOR_NOT_FOUND}; 409 {@code PRICE_NOT_SET}.
     */
    public Preview quote(UUID org, String sector, String tierCode) {
        Subscription s = core.find(org);
        if (s == null) throw new ApiError(HttpStatus.NOT_FOUND, "This organisation has no such sector.", "SECTOR_NOT_FOUND");
        SubscriptionItem i = core.items(org).stream().filter(x -> x.getSectorCode().equalsIgnoreCase(sector == null ? "" : sector.strip()))
                .findFirst().orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "This organisation has no such sector.", "SECTOR_NOT_FOUND"));
        PriceBook.Tier to = ownerTier(i.getSectorCode(), tierCode, i.getTierCode());
        core.cyclePrice(s, i.getSectorCode(), to.code(), s.getBillingInterval());
        Plan plan = plan(org, s, core.items(org), i, to);
        Invoice.Kind kind = plan.now() && s.getPeriodEnd() != null ? Invoice.Kind.PRORATION : Invoice.Kind.RENEWAL;
        return preview(s, kind, plan.now() ? "NOW" : "AT_RENEWAL", plan.now() ? AppTime.today() : s.getPeriodEnd(), plan.drafts());
    }

    // ---- changing

    public record TierChange(Long version, String tier) {
    }

    public record VersionOnly(Long version) {
    }

    public record SubscriptionChange(Long version, Subscription.Interval interval, Subscription.Method paymentMethod, String billingName,
                                     String billingAddress, String tin, String billingEmail) {
    }

    /** What a tier change does: billed now (an upgrade of a billed line) with these lines, or later / free. */
    private record Plan(boolean now, boolean upgrade, List<BillingRules.LineDraft> drafts) {
    }

    private Plan plan(UUID org, Subscription s, List<SubscriptionItem> items, SubscriptionItem i, PriceBook.Tier to) {
        if (!BillingCore.billed(i) || s.getPeriodEnd() == null) {
            // on trial, or nothing billed yet: the tier just changes (a paid tier on a line with no cycle starts one)
            if (BillingCore.billed(i) && !to.free()) {
                LocalDate today = AppTime.today();
                LocalDate end = BillingRules.periodEnd(today, s.getBillingInterval());
                Map<String, Integer> ranks = core.ranks(s, items, Set.of(i.getSectorCode()), Map.of(i.getSectorCode(), to.code()), s.getBillingInterval());
                return new Plan(true, true, List.of(core.draft(s, i, to.code(), s.getBillingInterval(), today, end, today, end,
                        core.discountFor(ranks, i.getSectorCode()), false)));
            }
            return new Plan(false, false, List.of());
        }
        BigDecimal oldPrice = core.cyclePrice(s, i.getSectorCode(), i.getTierCode(), s.getBillingInterval());
        BigDecimal newPrice = core.cyclePrice(s, i.getSectorCode(), to.code(), s.getBillingInterval());
        if (newPrice.compareTo(oldPrice) <= 0) return new Plan(false, false, List.of());
        LocalDate today = AppTime.today();
        LocalDate from = today.isBefore(s.getPeriodStart()) ? s.getPeriodStart() : today;
        Map<String, Integer> newRanks = core.ranks(s, items, Set.of(), Map.of(i.getSectorCode(), to.code()), s.getBillingInterval());
        List<BillingRules.LineDraft> drafts = new ArrayList<>();
        // the unused days of what was paid for the old tier (nothing when the cycle is not paid yet)
        BillingRules.LineDraft credit = core.unusedCredit(org, i, from);
        if (credit != null) drafts.add(credit);
        drafts.add(core.draft(s, i, to.code(), s.getBillingInterval(), from, s.getPeriodEnd(), s.getPeriodStart(), s.getPeriodEnd(),
                core.discountFor(newRanks, i.getSectorCode()), false));
        return new Plan(true, true, drafts);
    }

    /** As {@link #openTier(String, String)}; a quoted tier (Enterprise) is only set by the platform: 409 {@code ENTERPRISE_BY_QUOTE}. */
    private PriceBook.Tier ownerTier(String sector, String tierCode, String current) {
        PriceBook.Tier to = openTier(sector, tierCode);
        if (to.quoted() && !to.code().equals(current)) {
            throw new ApiError(HttpStatus.CONFLICT, "The " + to.name() + " tier is sold by quote. Talk to sales to move to it.", "ENTERPRISE_BY_QUOTE");
        }
        return to;
    }

    private PriceBook.Tier openTier(String sector, String tierCode) {
        PriceBook.Tier to = book.requireTier(tierCode);
        if (!to.openTo(sector)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The " + to.name() + " tier is not open to this sector.", "TIER_NOT_OPEN");
        }
        return to;
    }

    /**
     * {@code PATCH /billing/items/{sector}}: moves the sector to another tier. A tier up on a billed line takes effect at
     * once, with a PRORATION invoice; a tier down waits for the renewal ({@code nextTierCode}); on trial it simply
     * changes. 409 {@code OVER_TIER_LIMIT} when the sector holds more than the lower tier allows, {@code LINE_CLOSED} on
     * a read-only or cancelled line, {@code PRICE_NOT_SET}; 400 {@code TIER_UNKNOWN}, {@code TIER_NOT_OPEN}.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public BillingView changeTier(UUID org, String sector, TierChange in) {
        return changeTier(org, sector, in, false);
    }

    /**
     * The platform moves a sector to a tier, a quoted one (Enterprise) too; otherwise as the owner's change. Called by
     * the platform, as the system with the organisation bound.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public BillingView changeTierForPlatform(UUID org, String sector, TierChange in) {
        return changeTier(org, sector, in, true);
    }

    private BillingView changeTier(UUID org, String sector, TierChange in, boolean platform) {
        Subscription s = core.lock(org);
        List<SubscriptionItem> items = core.syncedItems(org, s);
        SubscriptionItem i = core.item(org, s, sector);
        String wanted = in == null ? null : in.tier();
        PriceBook.Tier to = platform ? openTier(i.getSectorCode(), wanted) : ownerTier(i.getSectorCode(), wanted, i.getTierCode());
        BillingCore.requireVersion(i, in.version());
        if (i.getStatus() == SubscriptionItem.Status.READ_ONLY || i.getStatus() == SubscriptionItem.Status.CANCELLED) {
            throw new ApiError(HttpStatus.CONFLICT, "Pay what is due (or resume the sector) before changing its tier.", "LINE_CLOSED");
        }
        if (!to.free()) core.cyclePrice(s, i.getSectorCode(), to.code(), s.getBillingInterval());
        requireRenewed(s);
        if (to.code().equals(i.getTierCode())) {
            i.setNextTierCode(null);
            cs.save(i);
            core.replacePendingRenewal(org, s);
            return view(org, s, core.items(org));
        }
        requireRoom(org, i.getSectorCode(), to);
        Plan plan = plan(org, s, items, i, to);
        Invoice made = null;
        if (plan.now()) {
            i.setTierCode(to.code());
            i.setNextTierCode(null);
            cs.save(i);
            if (s.getPeriodEnd() == null) {
                LocalDate today = AppTime.today();
                s.setPeriodStart(today);
                s.setPeriodEnd(BillingRules.periodEnd(today, s.getBillingInterval()));
                if (i.getBilledFrom() == null) i.setBilledFrom(today);
                made = core.issue(org, s, Invoice.Kind.RENEWAL, s.getPeriodStart(), s.getPeriodEnd(), s.getBillingInterval(), plan.drafts(),
                        BillingCore.dueOn(s, today));
                if (made != null) core.collect(org, s, made);
            } else {
                made = core.issue(org, s, Invoice.Kind.PRORATION, AppTime.today(), s.getPeriodEnd(), s.getBillingInterval(), plan.drafts(),
                        BillingCore.dueOn(s, AppTime.today()));
                if (made != null) core.collect(org, s, made);
            }
        } else if (BillingCore.billed(i) && s.getPeriodEnd() != null) {
            i.setNextTierCode(to.code());
        } else {
            i.setTierCode(to.code());
            i.setNextTierCode(null);
        }
        cs.save(i);
        // the next cycle's renewal, made ahead, follows the new tier
        core.replacePendingRenewal(org, s);
        return view(org, s, core.items(org), made);
    }

    /** 409 {@code OVER_TIER_LIMIT}: the sector already holds more assets or storage than the tier allows. */
    private void requireRoom(UUID org, String sector, PriceBook.Tier to) {
        BillingCore.Usage u = core.usage(org).get(sector);
        if (u == null) return;
        if ((to.assetLimit() != null && u.assets() > to.assetLimit()) || u.storageBytes() > to.storageBytes()) {
            throw new ApiError(HttpStatus.CONFLICT, "This sector holds more than the " + to.name() + " tier allows (" + u.assets() + " assets).",
                    "OVER_TIER_LIMIT");
        }
    }

    /**
     * {@code POST /billing/items/{sector}/cancel}: the sector ends at the end of the paid cycle (or its trial), and can
     * be resumed until then; a read-only line ends at once. 409 {@code LINE_CLOSED} when already cancelled.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public BillingView cancel(UUID org, String sector, VersionOnly in) {
        Subscription s = core.lock(org);
        SubscriptionItem i = core.item(org, s, sector);
        BillingCore.requireVersion(i, in == null ? null : in.version());
        switch (i.getStatus()) {
            case CANCELLED -> throw new ApiError(HttpStatus.CONFLICT, "This sector is already cancelled.", "LINE_CLOSED");
            case READ_ONLY -> core.setStatus(org, i, SubscriptionItem.Status.CANCELLED);
            case ACTIVE, GRACE -> {
                if (s.getPeriodEnd() == null || core.tier(i.getTierCode()).free()) core.setStatus(org, i, SubscriptionItem.Status.CANCELLED);
                else {
                    i.setCancelAtPeriodEnd(true);
                    cs.save(i);
                }
            }
            case TRIAL -> {
                i.setCancelAtPeriodEnd(true);
                cs.save(i);
            }
        }
        core.replacePendingRenewal(org, s);
        return view(org, s, core.items(org));
    }

    /**
     * {@code POST /billing/items/{sector}/resume}: undoes a cancellation still waiting, or brings back a cancelled
     * sector (billed from today for the rest of the cycle). 409 {@code LINE_NOT_CANCELLED}.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public BillingView resume(UUID org, String sector, VersionOnly in) {
        Subscription s = core.lock(org);
        List<SubscriptionItem> items = core.syncedItems(org, s);
        SubscriptionItem i = core.item(org, s, sector);
        BillingCore.requireVersion(i, in == null ? null : in.version());
        Invoice made = null;
        if (i.isCancelAtPeriodEnd()) {
            i.setCancelAtPeriodEnd(false);
            cs.save(i);
        } else if (i.getStatus() == SubscriptionItem.Status.CANCELLED) {
            // what it owes from before comes first (cancelling a read-only sector does not clear it)
            if (core.overdue(org, i.getId())) {
                throw new ApiError(HttpStatus.CONFLICT, "Pay the overdue invoice of this sector before bringing it back.", "INVOICE_OVERDUE");
            }
            made = startBilling(org, s, items, i);
        } else {
            throw new ApiError(HttpStatus.CONFLICT, "This sector is not cancelled.", "LINE_NOT_CANCELLED");
        }
        core.replacePendingRenewal(org, s);
        return view(org, s, core.items(org), made);
    }

    /**
     * A line starts being billed today (a trial ended, a cancelled sector came back, an old active line): billed for the
     * rest of the cycle, or a cycle starts today. ACTIVE with a payment method, GRACE without one. Returns the invoice
     * made (null for a free tier or nothing to bill).
     */
    @Transactional(noRollbackFor = ApiError.class)
    public Invoice startBilling(UUID org, Subscription s, List<SubscriptionItem> items, SubscriptionItem i) {
        LocalDate today = AppTime.today();
        PriceBook.Tier tier = core.tier(i.getTierCode());
        // the price first: nothing changes when it is not set (409 PRICE_NOT_SET), nor before the cycle has rolled
        if (!tier.free()) core.cyclePrice(s, i.getSectorCode(), tier.code(), s.getBillingInterval());
        requireRenewed(s);
        if (tier.free()) {
            if (i.getBilledFrom() == null) i.setBilledFrom(today);
            core.setStatus(org, i, SubscriptionItem.Status.ACTIVE);
            return null;
        }
        boolean newCycle = s.getPeriodEnd() == null;
        if (newCycle) {
            s.setPeriodStart(today);
            s.setPeriodEnd(BillingRules.periodEnd(today, s.getBillingInterval()));
            cs.save(s);
        }
        Map<String, Integer> ranks = core.ranks(s, items, Set.of(i.getSectorCode()), Map.of(), s.getBillingInterval());
        BillingRules.LineDraft d = core.draft(s, i, i.getTierCode(), s.getBillingInterval(), today, s.getPeriodEnd(), s.getPeriodStart(),
                s.getPeriodEnd(), core.discountFor(ranks, i.getSectorCode()), false);
        if (i.getBilledFrom() == null) i.setBilledFrom(today);
        LocalDate due = BillingCore.dueOn(s, today);
        if (s.getPaymentMethod() == null) {
            i.setGraceEndsOn(due.plusDays(book.graceDays()));
            core.setStatus(org, i, SubscriptionItem.Status.GRACE);
        } else {
            core.setStatus(org, i, SubscriptionItem.Status.ACTIVE);
        }
        Invoice inv = core.issue(org, s, newCycle ? Invoice.Kind.RENEWAL : Invoice.Kind.PRORATION, today, s.getPeriodEnd(), s.getBillingInterval(),
                List.of(d), due);
        if (inv != null) core.collect(org, s, inv);
        // the next cycle's renewal, if made ahead already, takes the line in
        core.replacePendingRenewal(org, s);
        return inv;
    }

    /** 409 {@code RENEWAL_DUE}: the cycle has ended and the renewal job has not rolled it yet (it does at 06:00). */
    private static void requireRenewed(Subscription s) {
        if (s.getPeriodEnd() != null && !s.getPeriodEnd().isAfter(AppTime.today())) {
            throw new ApiError(HttpStatus.CONFLICT, "Your subscription is renewing. Try again in a little while.", "RENEWAL_DUE");
        }
    }

    /**
     * {@code PATCH /billing}: the interval, payment method and billing details. Monthly to yearly starts a yearly cycle
     * today (the unused part of the month is credited); yearly to monthly waits for the yearly renewal.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public BillingView update(UUID org, SubscriptionChange in) {
        Subscription s = core.lock(org);
        List<SubscriptionItem> items = core.syncedItems(org, s);
        BillingCore.requireVersion(s, in == null ? null : in.version());
        // every check before anything changes (the transaction is kept on a 4xx)
        String name = in.billingName() == null ? null : BillingRules.text(in.billingName(), 200, "The billing name", "billingName");
        String address = in.billingAddress() == null ? null : BillingRules.text(in.billingAddress(), 500, "The billing address", "billingAddress");
        String tin = in.tin() == null ? null : BillingRules.text(in.tin(), 40, "The TIN", "tin");
        String mail = in.billingEmail() == null ? null : email(in.billingEmail());
        boolean intervalChange = in.interval() != null && in.interval() != s.getBillingInterval();
        if (intervalChange && s.getPeriodEnd() != null) requireRenewed(s);
        if (intervalChange && s.getPeriodEnd() != null && in.interval() == Subscription.Interval.YEARLY) {
            // the yearly prices must exist before anything changes
            for (SubscriptionItem i : items) {
                if (BillingCore.billed(i) && !i.isCancelAtPeriodEnd()) {
                    String tier = i.getNextTierCode() != null ? i.getNextTierCode() : i.getTierCode();
                    if (!core.tier(tier).free()) core.cyclePrice(s, i.getSectorCode(), tier, Subscription.Interval.YEARLY);
                }
            }
        }
        if (in.paymentMethod() != null) s.setPaymentMethod(in.paymentMethod());
        if (in.billingName() != null) s.setBillingName(name);
        if (in.billingAddress() != null) s.setBillingAddress(address);
        if (in.tin() != null) s.setTin(tin);
        if (in.billingEmail() != null) s.setBillingEmail(mail);
        Invoice made = null;
        if (intervalChange) {
            if (s.getPeriodEnd() == null) {
                core.convertCouponCycles(s, s.getBillingInterval(), in.interval());
                s.setBillingInterval(in.interval());
                s.setNextInterval(null);
            } else if (in.interval() == Subscription.Interval.YEARLY) {
                made = toYearly(org, s, items);
            } else {
                s.setNextInterval(Subscription.Interval.MONTHLY);
                core.replacePendingRenewal(org, s);
            }
        } else if (in.interval() != null && s.getNextInterval() != null) {
            s.setNextInterval(null);
            core.replacePendingRenewal(org, s);
        }
        cs.save(s);
        return view(org, s, core.items(org), made);
    }

    private Invoice toYearly(UUID org, Subscription s, List<SubscriptionItem> items) {
        LocalDate today = AppTime.today();
        LocalDate from = today.isBefore(s.getPeriodStart()) ? s.getPeriodStart() : today;
        List<SubscriptionItem> billed = items.stream().filter(BillingCore::billed).filter(i -> !core.tier(i.getTierCode()).free()).toList();
        // the month's renewal made ahead is replaced by the yearly invoice
        core.replacePendingRenewal(org, s);
        List<BillingRules.LineDraft> drafts = new ArrayList<>();
        for (SubscriptionItem i : billed) {
            if (i.isCancelAtPeriodEnd()) continue;
            // the unused days of what was paid this month
            BillingRules.LineDraft credit = core.unusedCredit(org, i, from);
            if (credit != null) drafts.add(credit);
        }
        LocalDate end = BillingRules.periodEnd(today, Subscription.Interval.YEARLY);
        List<SubscriptionItem> staying = billed.stream().filter(i -> !i.isCancelAtPeriodEnd()).toList();
        Map<String, String> tiers = new HashMap<>();
        for (SubscriptionItem i : staying) if (i.getNextTierCode() != null) tiers.put(i.getSectorCode(), i.getNextTierCode());
        Map<String, Integer> yearRanks = core.ranks(s, staying, Set.of(), tiers, Subscription.Interval.YEARLY);
        for (SubscriptionItem i : staying) {
            String tier = tiers.getOrDefault(i.getSectorCode(), i.getTierCode());
            if (core.tier(tier).free()) continue;
            drafts.add(core.draft(s, i, tier, Subscription.Interval.YEARLY, today, end, today, end, core.discountFor(yearRanks, i.getSectorCode()), false));
        }
        // the lines leaving at the end of the month end now, as the month they paid for is credited
        for (SubscriptionItem i : billed) if (i.isCancelAtPeriodEnd()) core.setStatus(org, i, SubscriptionItem.Status.CANCELLED);
        for (SubscriptionItem i : staying) {
            if (i.getNextTierCode() != null) {
                i.setTierCode(i.getNextTierCode());
                i.setNextTierCode(null);
                cs.save(i);
            }
        }
        core.convertCouponCycles(s, s.getBillingInterval(), Subscription.Interval.YEARLY);
        s.setBillingInterval(Subscription.Interval.YEARLY);
        s.setNextInterval(null);
        s.setPeriodStart(today);
        s.setPeriodEnd(end);
        Invoice inv = core.issue(org, s, Invoice.Kind.PRORATION, today, end, Subscription.Interval.YEARLY, drafts, BillingCore.dueOn(s, today));
        // the new year is a cycle of its own: a repeating coupon it took spends one
        if (inv != null && inv.getCouponCode() != null && s.getCouponCyclesLeft() != null) {
            s.setCouponCyclesLeft(Math.max(0, s.getCouponCyclesLeft() - 1));
        }
        if (inv != null) core.collect(org, s, inv);
        return inv;
    }

    private static String email(String text) {
        String e = BillingRules.text(text, 254, "The billing email", "billingEmail");
        if (e != null && !e.matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Enter a valid billing email.", "EMAIL_INVALID");
        }
        return e;
    }

    // ---- coupons

    public record CouponIn(String code) {
    }

    /**
     * {@code POST /billing/coupon}: applies a coupon to the next invoices. 409 {@code COUPON_INVALID} (unknown, inactive,
     * past its last day, another currency, used by the organisation before), {@code COUPON_USED_UP} (its maximum reached).
     */
    @Transactional(noRollbackFor = ApiError.class)
    public BillingView applyCoupon(UUID org, CouponIn in) {
        return redeem(org, in, false);
    }

    /**
     * The platform applies a coupon to the organisation (FOUNDING30 and the other platform-only coupons), with the same
     * checks. Called by the platform, as the system with the organisation bound.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public BillingView applyCouponForPlatform(UUID org, CouponIn in) {
        return redeem(org, in, true);
    }

    private BillingView redeem(UUID org, CouponIn in, boolean platform) {
        Subscription s = core.lock(org);
        PriceBook.Coupon c = book.couponByCode(in == null ? null : in.code()).filter(PriceBook.Coupon::active)
                .filter(x -> platform || !x.platformOnly())
                .orElseThrow(() -> new ApiError(HttpStatus.CONFLICT, "This coupon is not valid.", "COUPON_INVALID"));
        if (c.redeemBy() != null && c.redeemBy().isBefore(AppTime.today())) {
            throw new ApiError(HttpStatus.CONFLICT, "This coupon has expired.", "COUPON_INVALID");
        }
        if (c.amountOff() != null && !c.currency().equals(s.getCurrency())) {
            throw new ApiError(HttpStatus.CONFLICT, "This coupon is for another currency.", "COUPON_INVALID");
        }
        if (CouponRedemption.query(cs.getEm()).where(CouponRedemption._organisationId, org).andWhere(CouponRedemption._couponId, c.id())
                .andWhereIsNull(CouponRedemption._deletedAt).execute() != null) {
            throw new ApiError(HttpStatus.CONFLICT, "This organisation has used this coupon already.", "COUPON_INVALID");
        }
        // the maximum is platform-wide: one redemption of the coupon at a time is counted against it
        cs.sql("SELECT pg_advisory_xact_lock(hashtextextended(:k, 0)) IS NOT NULL").param("k", "coupon:" + c.id()).scalar(Boolean.class);
        if (c.maxRedemptions() != null && book.redemptions(c.id()) >= c.maxRedemptions()) {
            throw new ApiError(HttpStatus.CONFLICT, "This coupon has been used up.", "COUPON_USED_UP");
        }
        core.replacePendingRenewal(org, s);
        CouponRedemption r = new CouponRedemption();
        r.setId(JavaUtils.genId());
        r.setOrganisationId(org);
        r.setCouponId(c.id());
        r.setSubscriptionId(s.getId());
        r.setRedeemedAt(AppTime.now());
        cs.save(r);
        s.setCouponId(c.id());
        // a repeating coupon's cycles are months: a yearly plan takes one cycle for each twelve
        s.setCouponCyclesLeft("REPEATING".equals(c.duration()) ? BillingRules.couponCycles(c.durationCycles(), s.getBillingInterval()) : null);
        cs.save(s);
        return view(org, s, core.syncedItems(org, s));
    }

    /**
     * Whether an invoice of the organisation (not voided) took a discount from the coupon; an unknown coupon counts as
     * used. The renewal made ahead (open, for the next period) does not count: taking the coupon off issues it again
     * without it. What {@code used} in the coupon view says, and what decides whether taking it off gives it back.
     */
    private boolean couponUsed(UUID org, Subscription s, UUID couponId) {
        PriceBook.Coupon c = couponId == null ? null : book.coupon(couponId).orElse(null);
        if (c == null) return true;
        Long n = cs.sql("""
                        SELECT count(*) FROM invoice WHERE organisation_id = :org AND coupon_code = :code AND status <> 'VOID' AND deleted_at IS NULL
                          AND NOT (kind = 'RENEWAL' AND status = 'OPEN' AND period_start IS NOT DISTINCT FROM CAST(:next AS date))""")
                .param("org", org).param("code", c.code()).param("next", s.getPeriodEnd()).scalar(Long.class);
        return n != null && n > 0;
    }

    /**
     * {@code DELETE /billing/coupon}: takes the coupon off. Taken off before any invoice used it (during a trial, say),
     * the coupon is given back: the organisation may apply it again, and it no longer counts towards its maximum. Once
     * an invoice has used it, it stays used.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public BillingView removeCoupon(UUID org) {
        Subscription s = core.lock(org);
        UUID couponId = s.getCouponId();
        boolean used = couponId == null || couponUsed(org, s, couponId);
        // the renewal made ahead goes first (voiding it would otherwise put a ONCE coupon back)
        core.replacePendingRenewal(org, s);
        if (!used) {
            CouponRedemption.query(cs.getEm()).where(CouponRedemption._organisationId, org).andWhere(CouponRedemption._couponId, couponId)
                    .list().forEach(r -> {
                        cs.delete(r);
                        // a hard delete the entity listener does not see: recorded here
                        audit.record(org, com.pointregister.utils.CurrentUser.id(), "COUPON_GIVEN_BACK", "coupon_redemption", r.getId(),
                                Map.of("couponId", couponId.toString()));
                    });
        }
        s.setCouponId(null);
        s.setCouponCyclesLeft(null);
        cs.save(s);
        return view(org, s, core.syncedItems(org, s));
    }
}
