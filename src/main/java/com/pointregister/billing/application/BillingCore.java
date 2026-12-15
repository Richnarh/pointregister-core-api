package com.pointregister.billing.application;

import com.pointregister.billing.domain.*;
import com.pointregister.catalogue.application.SectorService;
import com.pointregister.catalogue.domain.OrganisationSector;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * What the billing services and the renewal job share: the subscription and its lines, their status (kept in step with
 * the sector's), the multi-sector ranks, and making invoices. Every method takes the organisation explicitly: the job
 * runs in the system context with the organisation bound.
 */
@Component
class BillingCore {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<SubscriptionItem.Status> BILLED = EnumSet.of(SubscriptionItem.Status.ACTIVE, SubscriptionItem.Status.GRACE);

    private final CrudService cs;
    private final PriceBook book;
    private final SectorService sectors;
    private final ObjectProvider<PaymentGateway> gateways;

    BillingCore(CrudService cs, PriceBook book, SectorService sectors, ObjectProvider<PaymentGateway> gateways) {
        this.cs = cs;
        this.book = book;
        this.sectors = sectors;
        this.gateways = gateways;
    }

    PaymentGateway gateway() {
        PaymentGateway g = gateways.getIfAvailable();
        return g != null ? g : due -> PaymentGateway.Outcome.NOTHING;
    }

    // ---- subscription and lines

    /** The organisation's subscription, made on first use (one per organisation, safe against two at once). */
    Subscription subscription(UUID org) {
        Subscription s = find(org);
        if (s != null) return s;
        cs.sql("""
                        INSERT INTO subscription (id, organisation_id, created_at, created_by) VALUES (:id, :org, now(), :by)
                        ON CONFLICT (organisation_id) DO NOTHING""")
                .param("id", JavaUtils.genId()).param("org", org).param("by", com.pointregister.config.Auditor.current()).update();
        return find(org);
    }

    Subscription find(UUID org) {
        return Subscription.query(cs.getEm()).where(Subscription._organisationId, org).andWhereIsNull(Subscription._deletedAt).execute();
    }

    /** The subscription locked for the rest of the transaction. */
    Subscription lock(UUID org) {
        Subscription s = subscription(org);
        cs.getEm().refresh(s, LockModeType.PESSIMISTIC_WRITE);
        return s;
    }

    /** 409 {@code VERSION_CONFLICT}, 400 {@code VERSION_REQUIRED}. */
    static void requireVersion(com.pointregister.entities.BaseModel row, Long version) {
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (version != row.getVersion()) throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
    }

    List<SubscriptionItem> items(UUID org) {
        return SubscriptionItem.query(cs.getEm()).where(SubscriptionItem._organisationId, org).andWhereIsNull(SubscriptionItem._deletedAt)
                .orderByAsc(SubscriptionItem._sectorCode).list();
    }

    /**
     * The lines, one per enabled sector: a sector enabled before billing existed (or whose line is missing) gets one
     * now, as the sector stands.
     */
    List<SubscriptionItem> syncedItems(UUID org, Subscription s) {
        List<SubscriptionItem> items = new ArrayList<>(items(org));
        Set<String> have = new HashSet<>();
        items.forEach(i -> have.add(i.getSectorCode()));
        for (SectorService.EnabledSector e : sectors.enabled(org)) {
            if (have.contains(e.sectorCode())) continue;
            SubscriptionItem.Status st = switch (e.status()) {
                case TRIAL -> SubscriptionItem.Status.TRIAL;
                case ACTIVE -> SubscriptionItem.Status.ACTIVE;
                case SUSPENDED -> SubscriptionItem.Status.READ_ONLY;
                case CANCELLED -> SubscriptionItem.Status.CANCELLED;
            };
            items.add(newItem(org, s, e.sectorCode(), st, e.trialEndsAt()));
        }
        items.sort(Comparator.comparing(SubscriptionItem::getSectorCode));
        return items;
    }

    SubscriptionItem newItem(UUID org, Subscription s, String sector, SubscriptionItem.Status status, OffsetDateTime trialEndsAt) {
        SubscriptionItem i = new SubscriptionItem();
        i.setId(JavaUtils.genId());
        i.setOrganisationId(org);
        i.setSubscriptionId(s.getId());
        i.setSectorCode(sector);
        i.setTierCode(BillingRules.DEFAULT_TIER);
        i.setStatus(status);
        i.setTrialEndsAt(status == SubscriptionItem.Status.TRIAL ? trialEndsAt : null);
        if (status == SubscriptionItem.Status.CANCELLED) i.setCancelledOn(AppTime.today());
        return cs.save(i);
    }

    /** 404 {@code SECTOR_NOT_FOUND}: the organisation has no such sector. */
    SubscriptionItem item(UUID org, Subscription s, String sectorCode) {
        String code = sectorCode == null ? "" : sectorCode.strip().toUpperCase(Locale.ROOT);
        return syncedItems(org, s).stream().filter(i -> i.getSectorCode().equals(code)).findFirst()
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "This organisation has no such sector.", "SECTOR_NOT_FOUND"));
    }

    /** Moves a line, and its sector with it: TRIAL, ACTIVE (and GRACE) in use, READ_ONLY suspended, CANCELLED. */
    void setStatus(UUID org, SubscriptionItem i, SubscriptionItem.Status status) {
        i.setStatus(status);
        if (status != SubscriptionItem.Status.GRACE) i.setGraceEndsOn(null);
        if (status == SubscriptionItem.Status.CANCELLED) {
            i.setCancelledOn(AppTime.today());
            i.setCancelAtPeriodEnd(false);
            i.setNextTierCode(null);
        }
        cs.save(i);
        sectors.setBillingStatus(org, i.getSectorCode(), switch (status) {
            case TRIAL -> OrganisationSector.Status.TRIAL;
            case ACTIVE, GRACE -> OrganisationSector.Status.ACTIVE;
            case READ_ONLY -> OrganisationSector.Status.SUSPENDED;
            case CANCELLED -> OrganisationSector.Status.CANCELLED;
        });
    }

    static boolean billed(SubscriptionItem i) {
        return BILLED.contains(i.getStatus());
    }

    // ---- prices and ranks

    PriceBook.Tier tier(String code) {
        return book.tier(code).orElseThrow(() -> new IllegalStateException("Tier " + code + " is missing"));
    }

    /** A line's price for a whole cycle at its tier today (zero when free; the agreed price while one is in force). */
    BigDecimal cyclePrice(Subscription s, String sector, String tierCode, Subscription.Interval interval) {
        PriceAgreement a = agreement(s.getOrganisationId(), sector, tierCode, interval, s.getCurrency(), AppTime.today());
        return a != null ? BillingRules.money(a.getAmount()) : book.requirePrice(sector, tier(tierCode), interval, s.getCurrency());
    }

    /**
     * The organisation's agreed price for the sector on the tier and interval on {@code day}, or null: one for the sector
     * comes before one for every sector. An agreement in another currency than the subscription's never applies.
     */
    PriceAgreement agreement(UUID org, String sector, String tierCode, Subscription.Interval interval, String currency, LocalDate day) {
        if (org == null) return null;
        List<PriceAgreement> found = cs.getEm().createQuery("""
                        SELECT a FROM PriceAgreement a WHERE a.organisationId = :org AND a.tierCode = :tier AND a.billingInterval = :interval
                          AND a.currency = :currency AND (a.sectorCode = :sector OR a.sectorCode IS NULL) AND a.startsOn <= :day
                          AND (a.endsOn IS NULL OR a.endsOn >= :day) AND a.deletedAt IS NULL
                        ORDER BY CASE WHEN a.sectorCode IS NULL THEN 1 ELSE 0 END, a.startsOn DESC""", PriceAgreement.class)
                .setParameter("org", org).setParameter("tier", tierCode).setParameter("interval", interval).setParameter("currency", currency)
                .setParameter("sector", sector).setParameter("day", day).setMaxResults(1).getResultList();
        return found.isEmpty() ? null : found.getFirst();
    }

    /**
     * The multi-sector rank of each paid line: the lines billed now (active or in grace, on a paid tier), plus
     * {@code also} (a line about to be billed), with {@code tierOverride} (a sector moving to another tier).
     */
    Map<String, Integer> ranks(Subscription s, List<SubscriptionItem> items, Set<String> also, Map<String, String> tierOverride,
                               Subscription.Interval interval) {
        Map<String, BigDecimal> paid = new HashMap<>();
        for (SubscriptionItem i : items) {
            if (!billed(i) && !also.contains(i.getSectorCode())) continue;
            String t = tierOverride.getOrDefault(i.getSectorCode(), i.getTierCode());
            if (tier(t).free()) continue;
            book.price(i.getSectorCode(), t, interval, s.getCurrency()).ifPresent(p -> paid.put(i.getSectorCode(), p.amount()));
        }
        return BillingRules.ranks(paid);
    }

    BigDecimal discountFor(Map<String, Integer> ranks, String sector) {
        Integer r = ranks.get(sector);
        return r == null ? BigDecimal.ZERO : BillingRules.discountPercent(r, book.discountSteps());
    }

    /** A line billed from {@code from} to {@code to} of the cycle [{@code cycleStart}, {@code cycleEnd}). */
    BillingRules.LineDraft draft(Subscription s, SubscriptionItem i, String tierCode, Subscription.Interval interval, LocalDate from,
                                 LocalDate to, LocalDate cycleStart, LocalDate cycleEnd, BigDecimal discountPercent, boolean credit) {
        PriceBook.Tier tier = tier(tierCode);
        // the price agreed for the line on its first day comes before the price list
        PriceAgreement agreed = agreement(s.getOrganisationId(), i.getSectorCode(), tierCode, interval, s.getCurrency(), from);
        BigDecimal full = agreed != null ? BillingRules.money(agreed.getAmount()) : book.requirePrice(i.getSectorCode(), tier, interval, s.getCurrency());
        String what = sectorName(i.getSectorCode()) + ", " + tier.name() + " (" + (interval == Subscription.Interval.YEARLY ? "yearly" : "monthly") + ")";
        if (agreed != null) what = what + ", agreed price" + (agreed.getReference() == null ? "" : ", ref " + agreed.getReference());
        if (credit) what = "Unused time on " + what;
        else if (!from.equals(cycleStart) || !to.equals(cycleEnd)) what = what + ", part of the cycle";
        boolean noDiscounts = agreed != null && !agreed.isAllowDiscounts();
        return new BillingRules.LineDraft(i.getId(), i.getSectorCode(), tierCode, what, from, to, full, BillingRules.days(from, to),
                BillingRules.days(cycleStart, cycleEnd), noDiscounts ? BigDecimal.ZERO : discountPercent, credit, noDiscounts);
    }

    String sectorName(String code) {
        String n = cs.sql("SELECT name FROM sector WHERE code = :c").param("c", code).scalar(String.class);
        return n == null ? code : n;
    }

    // ---- coupons

    /** The coupon in force on the subscription, or null. */
    PriceBook.Coupon coupon(Subscription s) {
        if (s.getCouponId() == null) return null;
        PriceBook.Coupon c = book.coupon(s.getCouponId()).orElse(null);
        if (c == null) return null;
        if ("REPEATING".equals(c.duration()) && s.getCouponCyclesLeft() != null && s.getCouponCyclesLeft() <= 0) return null;
        if (c.amountOff() != null && !Objects.equals(c.currency(), s.getCurrency())) return null;
        return c;
    }

    /**
     * The first day of the full price after a repeating coupon: the renewals not issued yet that its cycles left still
     * cover, from the next one. Null when no repeating coupon is in force or no cycle runs.
     */
    LocalDate couponFullPriceFrom(UUID org, Subscription s) {
        // the coupon as applied, its cycles spent or not (coupon(s) hides it once the last one is spent)
        PriceBook.Coupon c = s.getCouponId() == null ? null : book.coupon(s.getCouponId()).orElse(null);
        if (c == null || !"REPEATING".equals(c.duration()) || s.getCouponCyclesLeft() == null || s.getPeriodEnd() == null) return null;
        Subscription.Interval interval = s.getNextInterval() != null ? s.getNextInterval() : s.getBillingInterval();
        LocalDate next = s.getPeriodEnd();
        // the next renewal may be issued ahead already, its cycle spent
        Invoice ahead = Invoice.query(cs.getEm()).where(Invoice._organisationId, org).andWhere(Invoice._kind, Invoice.Kind.RENEWAL)
                .andWhere(Invoice._periodStart, next).andWhere(Invoice._status, "<>", Invoice.Status.VOID).andWhereIsNull(Invoice._deletedAt)
                .execute();
        if (s.getCouponCyclesLeft() <= 0) {
            // every cycle spent: the full price follows the last renewal that took it, or it has begun already
            Invoice last = ahead != null ? ahead : Invoice.query(cs.getEm()).where(Invoice._organisationId, org)
                    .andWhere(Invoice._kind, Invoice.Kind.RENEWAL).andWhere(Invoice._periodStart, s.getPeriodStart())
                    .andWhere(Invoice._status, "<>", Invoice.Status.VOID).andWhereIsNull(Invoice._deletedAt).execute();
            if (last == null || !c.code().equals(last.getCouponCode())) return null;
        }
        if (ahead != null) next = BillingRules.periodEnd(next, interval);
        for (int k = 0; k < s.getCouponCyclesLeft(); k++) next = BillingRules.periodEnd(next, interval);
        return next;
    }

    /**
     * A repeating coupon's cycles follow the billing interval: twelve monthly cycles left are one yearly one (a part
     * year counts whole), one yearly cycle left is twelve monthly ones. Call before the interval changes.
     */
    void convertCouponCycles(Subscription s, Subscription.Interval from, Subscription.Interval to) {
        if (from == to || s.getCouponId() == null || s.getCouponCyclesLeft() == null) return;
        int left = s.getCouponCyclesLeft();
        s.setCouponCyclesLeft(to == Subscription.Interval.YEARLY ? (left + 11) / 12 : left * 12);
    }

    // ---- invoices

    /** The coupon for an invoice of this kind: an amount off is taken once a cycle, on the renewal only. */
    PriceBook.Coupon coupon(Subscription s, Invoice.Kind kind) {
        PriceBook.Coupon c = coupon(s);
        return c != null && c.amountOff() != null && kind != Invoice.Kind.RENEWAL ? null : c;
    }

    /** Prices drafts without saving anything (a quote, the next invoice's preview). */
    BillingRules.Priced preview(Subscription s, Invoice.Kind kind, List<BillingRules.LineDraft> drafts) {
        PriceBook.Coupon c = coupon(s, kind);
        return BillingRules.price(drafts, c == null ? null : c.terms(), book.taxes(), s.getCreditBalance());
    }

    /**
     * Makes an invoice from the drafts, OPEN (PAID at once when nothing is due, its lines then activated), and takes the
     * credit used off the subscription; a coupon spends a cycle on a renewal. Null when there is nothing to bill.
     */
    Invoice issue(UUID org, Subscription s, Invoice.Kind kind, LocalDate from, LocalDate to, Subscription.Interval interval,
                  List<BillingRules.LineDraft> drafts, LocalDate dueOn) {
        if (drafts.isEmpty()) return null;
        PriceBook.Coupon c = coupon(s, kind);
        BillingRules.Priced p = BillingRules.price(drafts, c == null ? null : c.terms(), book.taxes(), s.getCreditBalance());
        if (p.total().signum() == 0 && p.lines().stream().allMatch(l -> l.amount().signum() == 0)) return null;
        LocalDate today = AppTime.today();
        Invoice inv = new Invoice();
        inv.setId(JavaUtils.genId());
        inv.setOrganisationId(org);
        inv.setSubscriptionId(s.getId());
        inv.setNumber(nextNumber("INVOICE", "PR-INV-", today.getYear()));
        inv.setKind(kind);
        inv.setBillingInterval(interval);
        inv.setPeriodStart(from);
        inv.setPeriodEnd(to);
        inv.setCurrency(s.getCurrency());
        inv.setSubtotal(p.subtotal());
        inv.setDiscountTotal(p.discountTotal());
        inv.setCouponTotal(p.couponTotal());
        inv.setTaxTotal(p.taxTotal());
        inv.setTotal(p.total());
        inv.setCreditApplied(p.creditApplied());
        inv.setAmountDue(p.amountDue());
        List<Map<String, Object>> taxes = new ArrayList<>();
        for (BillingRules.TaxLine t : p.taxes()) taxes.add(Map.of("name", t.name(), "rate", t.rate(), "amount", t.amount()));
        inv.setTaxes(JSON.writeValueAsString(taxes));
        inv.setBilledTo(JSON.writeValueAsString(billedTo(org, s)));
        inv.setCouponCode(c != null && p.couponTotal().signum() > 0 ? c.code() : null);
        if (inv.getCouponCode() != null) {
            inv.setCouponLabel(BillingRules.couponLabel(c.code(), c.description(), c.percentOff(), c.amountOff(), c.currency(), c.duration(),
                    BillingRules.couponCycles(c.durationCycles(), interval), kind == Invoice.Kind.RENEWAL ? s.getCouponCyclesLeft() : null, interval));
        }
        inv.setIssuedOn(today);
        inv.setDueOn(dueOn);
        inv.setAttempts(0);
        boolean nothingDue = p.amountDue().signum() == 0;
        inv.setStatus(nothingDue ? Invoice.Status.PAID : Invoice.Status.OPEN);
        if (nothingDue) inv.setPaidAt(AppTime.now());
        // a credit (a downgrade's unused days beyond the charge) is kept for the next invoices
        BigDecimal newCredit = s.getCreditBalance().subtract(p.creditApplied());
        if (p.total().signum() < 0) newCredit = newCredit.add(p.total().negate());
        s.setCreditBalance(BillingRules.money(newCredit));
        if (inv.getTotal().signum() < 0) {
            inv.setTotal(BigDecimal.ZERO.setScale(2));
        }
        cs.save(inv);
        int n = 0;
        for (BillingRules.PricedLine l : p.lines()) {
            InvoiceLine line = new InvoiceLine();
            line.setId(JavaUtils.genId());
            line.setOrganisationId(org);
            line.setInvoiceId(inv.getId());
            line.setSubscriptionItemId(l.draft().itemId());
            line.setSectorCode(l.draft().sectorCode());
            line.setTierCode(l.draft().tierCode());
            line.setDescription(l.draft().description());
            line.setPeriodStart(l.draft().from());
            line.setPeriodEnd(l.draft().to());
            line.setListAmount(l.listAmount());
            line.setDays(l.draft().days());
            line.setPeriodDays(l.draft().periodDays());
            line.setDiscountPercent(l.draft().discountPercent());
            line.setDiscount(l.discount());
            line.setCouponDiscount(l.couponDiscount());
            line.setAmount(l.amount());
            line.setSortOrder(n++);
            cs.save(line);
        }
        if (c != null && p.couponTotal().signum() > 0) {
            if ("ONCE".equals(c.duration())) {
                s.setCouponId(null);
                s.setCouponCyclesLeft(null);
            } else if ("REPEATING".equals(c.duration()) && kind == Invoice.Kind.RENEWAL && s.getCouponCyclesLeft() != null) {
                s.setCouponCyclesLeft(Math.max(0, s.getCouponCyclesLeft() - 1));
            }
        }
        cs.save(s);
        if (nothingDue) activatePaid(org, inv);
        return inv;
    }

    Map<String, Object> billedTo(UUID org, Subscription s) {
        Map<String, Object> m = new LinkedHashMap<>();
        String orgName = cs.sql("SELECT name FROM organisation WHERE id = :id").param("id", org).scalar(String.class);
        m.put("organisationName", orgName);
        if (s.getBillingName() != null) m.put("billingName", s.getBillingName());
        if (s.getBillingAddress() != null) m.put("address", s.getBillingAddress());
        if (s.getTin() != null) m.put("tin", s.getTin());
        if (s.getBillingEmail() != null) m.put("email", s.getBillingEmail());
        return m;
    }

    /** The next platform-wide number of a kind for the year, as {@code prefix + year + "-" + 000123}. */
    String nextNumber(String kind, String prefix, int year) {
        Long n = cs.sql("""
                        INSERT INTO billing_counter (kind, year, last_value) VALUES (:kind, :year, 1)
                        ON CONFLICT (kind, year) DO UPDATE SET last_value = billing_counter.last_value + 1
                        RETURNING last_value""")
                .param("kind", kind).param("year", year).scalar(Long.class);
        if (n == null) throw new IllegalStateException("Counter " + kind + " did not return a value");
        return prefix + year + "-" + String.format("%06d", n);
    }

    /** A paid invoice's lines in grace or read only are active again, and their sectors with them. */
    void activatePaid(UUID org, Invoice inv) {
        Set<UUID> itemIds = new HashSet<>();
        for (InvoiceLine l : InvoiceLine.query(cs.getEm()).where(InvoiceLine._invoiceId, inv.getId()).andWhereIsNull(InvoiceLine._deletedAt).list()) {
            if (l.getSubscriptionItemId() != null && l.getAmount().signum() > 0) itemIds.add(l.getSubscriptionItemId());
        }
        for (SubscriptionItem i : items(org)) {
            if (!itemIds.contains(i.getId())) continue;
            if (i.getStatus() == SubscriptionItem.Status.GRACE || i.getStatus() == SubscriptionItem.Status.READ_ONLY) {
                // unless another invoice of the line is still overdue
                if (otherOverdue(org, i.getId(), inv.getId())) continue;
                boolean wasReadOnly = i.getStatus() == SubscriptionItem.Status.READ_ONLY;
                setStatus(org, i, SubscriptionItem.Status.ACTIVE);
                // a read-only line was left out of the renewals since: unless an invoice covers today, the renewal job
                // bills it again from its next run (as a line never billed)
                if (wasReadOnly && !coveredToday(org, i.getId())) {
                    i.setBilledFrom(null);
                    cs.save(i);
                }
            }
        }
    }

    /** Whether an open or paid invoice bills the line for today. */
    private boolean coveredToday(UUID org, UUID itemId) {
        Long n = cs.sql("""
                        SELECT count(*) FROM invoice i JOIN invoice_line l ON l.invoice_id = i.id AND l.organisation_id = i.organisation_id
                        WHERE i.organisation_id = :org AND l.subscription_item_id = :item AND i.status IN ('OPEN', 'PAID')
                          AND l.amount > 0 AND l.period_start <= :today AND l.period_end > :today AND i.deleted_at IS NULL""")
                .param("org", org).param("item", itemId).param("today", AppTime.today()).scalar(Long.class);
        return n != null && n > 0;
    }

    /** Whether the line has an invoice still open past its due date. */
    boolean overdue(UUID org, UUID itemId) {
        return otherOverdue(org, itemId, new UUID(0, 0));
    }

    private boolean otherOverdue(UUID org, UUID itemId, UUID except) {
        Long n = cs.sql("""
                        SELECT count(*) FROM invoice i JOIN invoice_line l ON l.invoice_id = i.id AND l.organisation_id = i.organisation_id
                        WHERE i.organisation_id = :org AND l.subscription_item_id = :item AND i.id <> :except AND i.status = 'OPEN'
                          AND i.due_on < :today AND i.deleted_at IS NULL AND l.amount > 0""")
                .param("org", org).param("item", itemId).param("except", except).param("today", AppTime.today()).scalar(Long.class);
        return n != null && n > 0;
    }

    /** The void reason of a renewal invoice replaced because the subscription changed before it; the job issues it again. */
    static final String REPLACED = "Replaced: the subscription changed before the renewal";

    /**
     * Voids an open invoice: the credit it used goes back, and a coupon it spent is restored (a ONCE coupon put back
     * when none is in force, a REPEATING one given its cycle back). The subscription is locked by the caller.
     */
    void voidOpen(UUID org, Subscription s, Invoice inv, String reason) {
        inv.setStatus(Invoice.Status.VOID);
        inv.setVoidedAt(AppTime.now());
        inv.setVoidReason(reason);
        inv.setNextAttemptOn(null);
        cs.save(inv);
        if (inv.getCreditApplied().signum() > 0) s.setCreditBalance(BillingRules.money(s.getCreditBalance().add(inv.getCreditApplied())));
        if (inv.getCouponCode() != null) {
            book.couponByCode(inv.getCouponCode()).ifPresent(c -> {
                if ("ONCE".equals(c.duration()) && s.getCouponId() == null) {
                    s.setCouponId(c.id());
                } else if ("REPEATING".equals(c.duration()) && inv.getKind() == Invoice.Kind.RENEWAL && c.id().equals(s.getCouponId())
                        && s.getCouponCyclesLeft() != null) {
                    s.setCouponCyclesLeft(s.getCouponCyclesLeft() + 1);
                }
            });
        }
        cs.save(s);
    }

    /**
     * The next cycle's renewal invoice, made ahead and still open, no longer fits after a change (a tier, a cancellation,
     * the interval, the coupon): it is voided, and the renewal job issues it again from the subscription as it is now.
     */
    void replacePendingRenewal(UUID org, Subscription s) {
        if (s.getPeriodEnd() == null) return;
        for (Invoice inv : Invoice.query(cs.getEm()).where(Invoice._organisationId, org).andWhere(Invoice._kind, Invoice.Kind.RENEWAL)
                .andWhere(Invoice._periodStart, s.getPeriodEnd()).andWhere(Invoice._status, Invoice.Status.OPEN).andWhereIsNull(Invoice._deletedAt).list()) {
            voidOpen(org, s, inv, REPLACED);
        }
    }

    /**
     * The credit for the unused days of a line from {@code from}: what was paid for the line's current cycle (its paid
     * invoice line covering {@code from}, after discount and coupon), for the days left. Null when nothing paid covers it
     * (a line in grace, or a free tier).
     */
    BillingRules.LineDraft unusedCredit(UUID org, SubscriptionItem i, LocalDate from) {
        List<InvoiceLine> paid = cs.getEm().createQuery("""
                        SELECT l FROM InvoiceLine l, Invoice v WHERE v.id = l.invoiceId AND v.organisationId = :org AND l.organisationId = :org
                          AND l.subscriptionItemId = :item AND v.status = :paid AND l.amount > 0 AND l.periodStart <= :from AND l.periodEnd > :from
                          AND l.deletedAt IS NULL AND v.deletedAt IS NULL ORDER BY l.createdAt DESC""", InvoiceLine.class)
                .setParameter("org", org).setParameter("item", i.getId()).setParameter("paid", Invoice.Status.PAID).setParameter("from", from)
                .setMaxResults(1).getResultList();
        if (paid.isEmpty()) return null;
        InvoiceLine l = paid.getFirst();
        String what = "Unused time on " + sectorName(i.getSectorCode()) + ", " + tier(l.getTierCode()).name();
        return new BillingRules.LineDraft(i.getId(), i.getSectorCode(), l.getTierCode(), what, from, l.getPeriodEnd(), l.getAmount(),
                BillingRules.days(from, l.getPeriodEnd()), Math.max(1, l.getDays()), BigDecimal.ZERO, true);
    }

    /** The day an invoice is due: on the day for a card or link, {@value BillingRules#BANK_TRANSFER_DAYS} days later by bank transfer. */
    static LocalDate dueOn(Subscription s, LocalDate day) {
        return s.getPaymentMethod() == Subscription.Method.BANK_TRANSFER ? day.plusDays(BillingRules.BANK_TRANSFER_DAYS) : day;
    }

    /** Asks the gateway to collect an open invoice (Paystack only); counts the attempt and sets the next. */
    void collect(UUID org, Subscription s, Invoice inv) {
        if (inv.getStatus() != Invoice.Status.OPEN || s.getPaymentMethod() != Subscription.Method.PAYSTACK) return;
        inv.setAttempts(inv.getAttempts() + 1);
        inv.setNextAttemptOn(BillingRules.nextAttempt(inv.getDueOn(), inv.getAttempts(), AppTime.today()));
        cs.save(inv);
        gateway().collect(new PaymentGateway.InvoiceDue(org, inv.getId(), inv.getNumber(), inv.getAmountDue(), inv.getCurrency(),
                inv.getDueOn(), inv.getAttempts(), s.getBillingEmail()));
    }

    // ---- usage

    record Usage(String sectorCode, long assets, long storageBytes) {
    }

    /** Each sector's assets on the register (not disposed or transferred out) and the bytes of their media. */
    Map<String, Usage> usage(UUID org) {
        Map<String, Usage> out = new HashMap<>();
        cs.sql("""
                        SELECT a.sector_code, count(*) AS assets,
                               coalesce(sum((SELECT coalesce(sum(m.size_bytes), 0) FROM media m
                                             WHERE m.organisation_id = a.organisation_id AND m.deleted_at IS NULL
                                               AND ((m.target_type = 'asset' AND m.target_id = a.id)
                                                 OR (m.target_type = 'asset_event' AND m.target_id IN
                                                     (SELECT e.id FROM asset_event e WHERE e.organisation_id = a.organisation_id AND e.asset_id = a.id))))), 0) AS bytes
                        FROM asset a
                        WHERE a.organisation_id = :org AND a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')
                        GROUP BY a.sector_code""")
                .param("org", org)
                .list(r -> out.put(r.getString(0), new Usage(r.getString(0), r.longValue(1), r.longValue(2))));
        return out;
    }

    /** The limits a line has now: a trial's are the trial tier's. */
    PriceBook.Tier limitsOf(SubscriptionItem i) {
        return tier(i.getStatus() == SubscriptionItem.Status.TRIAL ? BillingRules.TRIAL_TIER : i.getTierCode());
    }
}
