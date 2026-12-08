package com.pointregister.demo.application;

import com.pointregister.billing.application.BillingLedger;
import com.pointregister.billing.application.BillingRules;
import com.pointregister.billing.application.RenewalJob;
import com.pointregister.billing.application.SubscriptionService;
import com.pointregister.billing.domain.Subscription;
import com.pointregister.catalogue.application.SectorService;
import com.pointregister.factory.CrudService;
import com.pointregister.platform.PlatformDb;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Subscriptions and billing (Phase 10): a price for every sector on Starter, Growth and Enterprise (monthly, and yearly at
 * ten months), three coupons, and six pilots in every state a subscription can be in. The history is made by the renewal
 * job itself, run on each past renewal day:
 * <ul>
 *     <li>Lakeside Academy: Education on Growth and Fleet on Starter (10% off), monthly by card; seven renewals paid,
 *     one of them after a failed charge.</li>
 *     <li>Meridian Civil Works: Construction on its trial, ending in five days.</li>
 *     <li>Coastline Beach Hotel: Hospitality's renewal four days overdue, in grace.</li>
 *     <li>Kente Events Rentals: Rental's renewal twenty days overdue, read only.</li>
 *     <li>Savannah Water Trust: NGO by bank transfer, last month paid, this month's invoice open.</li>
 *     <li>Ho Municipal Assembly: Public Sector yearly on Enterprise with the PUBLIC15 coupon.</li>
 * </ul>
 * Once (an organisation with an invoice is left as it is).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoBilling {
    private static final Logger log = LoggerFactory.getLogger(DemoBilling.class);
    /** Monthly prices in GHS by tier; yearly is ten months. */
    private static final Map<String, BigDecimal> MONTHLY = Map.of("STARTER", new BigDecimal("150.00"), "GROWTH", new BigDecimal("400.00"),
            "ENTERPRISE", new BigDecimal("1200.00"));

    private final PlatformDb platform;
    private final DemoOrganisations orgs;
    private final DemoSectorPacks packs;
    private final CrudService cs;
    private final RenewalJob job;
    private final BillingLedger ledger;
    private final SubscriptionService subscriptions;
    private final SectorService sectors;

    DemoBilling(PlatformDb platform, DemoOrganisations orgs, DemoSectorPacks packs, CrudService cs, RenewalJob job, BillingLedger ledger,
                SubscriptionService subscriptions, SectorService sectors) {
        this.platform = platform;
        this.orgs = orgs;
        this.packs = packs;
        this.cs = cs;
        this.job = job;
        this.ledger = ledger;
        this.subscriptions = subscriptions;
        this.sectors = sectors;
    }

    void build() {
        if (!platform.enabled()) {
            log.info("Demo data: billing needs the platform connection (platform.datasource.*): left out");
            return;
        }
        DemoSeeder.part("the price list and coupons", this::prices);
        LocalDate today = AppTime.today();
        DemoSeeder.part("Lakeside Academy's subscription", () -> scenario("EDUCATION", Map.of("EDUCATION", "GROWTH", "FLEET", "STARTER"),
                Subscription.Interval.MONTHLY, Subscription.Method.PAYSTACK, today.minusMonths(7), today.plusDays(1), 3, null));
        DemoSeeder.part("Meridian Civil Works' trial", this::trial);
        DemoSeeder.part("Coastline Beach Hotel in grace", () -> scenario("HOSPITALITY", Map.of("HOSPITALITY", "GROWTH"),
                Subscription.Interval.MONTHLY, Subscription.Method.PAYSTACK, today.minusDays(4).minusMonths(2), today.minusDays(4), -1, null));
        DemoSeeder.part("Kente Events Rentals read only", () -> scenario("RENTAL_EVENTS", Map.of("RENTAL_EVENTS", "STARTER"),
                Subscription.Interval.MONTHLY, Subscription.Method.PAYSTACK, today.minusDays(20).minusMonths(2), today.minusDays(20), -1, null));
        DemoSeeder.part("Savannah Water Trust by bank transfer", () -> scenario("NGO", Map.of("NGO", "STARTER"),
                Subscription.Interval.MONTHLY, Subscription.Method.BANK_TRANSFER, today.minusDays(2).minusMonths(2), today.minusDays(2), -1, null));
        DemoSeeder.part("Ho Municipal Assembly yearly with a coupon", () -> scenario("PUBLIC_SECTOR", Map.of("PUBLIC_SECTOR", "ENTERPRISE"),
                Subscription.Interval.YEARLY, Subscription.Method.PAYSTACK, today.minusDays(40).minusYears(1), today.plusDays(1), -1, "PUBLIC15"));
    }

    /** Every sector on the three paid tiers, monthly and yearly (only where no price is in force), and the coupons. */
    private void prices() {
        platform.inTransaction(jdbc -> {
            List<String> codes = jdbc.queryForList("SELECT code FROM sector ORDER BY code", String.class);
            for (String sector : codes) {
                for (Map.Entry<String, BigDecimal> t : MONTHLY.entrySet()) {
                    for (Subscription.Interval interval : Subscription.Interval.values()) {
                        BigDecimal amount = interval == Subscription.Interval.YEARLY ? t.getValue().multiply(BigDecimal.TEN) : t.getValue();
                        jdbc.update("""
                                INSERT INTO price (id, sector_code, tier_code, billing_interval, amount, currency, created_by)
                                VALUES (?, ?, ?, ?, ?, 'GHS', 'demo')
                                ON CONFLICT (sector_code, tier_code, billing_interval, currency) WHERE is_active DO NOTHING""",
                                JavaUtils.genId(), sector, t.getKey(), interval.name(), amount);
                    }
                }
            }
            coupon(jdbc, "WELCOME20", "20% off the first invoice", "20", null, "ONCE", null, new String[0]);
            coupon(jdbc, "PUBLIC15", "15% off Public Sector for three renewals", "15", null, "REPEATING", 3, new String[]{"PUBLIC_SECTOR"});
            coupon(jdbc, "SCHOOLS100", "GHS 100 off Education every month", null, "100.00", "FOREVER", null, new String[]{"EDUCATION"});
            return null;
        });
    }

    private static void coupon(org.springframework.jdbc.core.JdbcTemplate jdbc, String code, String description, String percent, String amount,
                               String duration, Integer cycles, String[] sectors) {
        jdbc.update("""
                        INSERT INTO coupon (id, code, description, percent_off, amount_off, currency, duration, duration_cycles, sector_codes, created_by)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'demo')
                        ON CONFLICT ((upper(code))) DO NOTHING""",
                JavaUtils.genId(), code, description, percent == null ? null : new BigDecimal(percent), amount == null ? null : new BigDecimal(amount),
                amount == null ? null : "GHS", duration, cycles, sectors);
    }

    /**
     * Puts the pilot's lines on their tiers, active and billed from {@code firstStart}, then runs the renewal job on every
     * renewal day up to today. The renewals before {@code unpaidFrom} are paid on their day (the {@code failedRenewal}-th
     * one two days late, after a failed charge); the rest stay open. A last run today moves overdue lines into grace and
     * read only.
     */
    private void scenario(String pilotSector, Map<String, String> tiers, Subscription.Interval interval, Subscription.Method method,
                          LocalDate firstStart, LocalDate unpaidFrom, int failedRenewal, String couponCode) {
        DemoContext d = packs.pilotOf(pilotSector);
        if (d == null || orgs.has(d, "invoice")) return;
        // a second sector of the pilot (Lakeside's Fleet)
        for (String sector : tiers.keySet()) {
            if (!hasLine(d, sector) && !sector.equals(pilotSector)) {
                // a pack in pilot: the organisation goes on its pilot list first
                packs.pilot(d.org, sector);
                d.as("owner", () -> sectors.enable(List.of(sector)));
            }
        }
        orgs.inOrganisation(d, () -> {
            ensureSubscription(d);
            cs.sql("""
                            UPDATE subscription SET billing_interval = :i, payment_method = :m, period_start = :ps, period_end = :pe,
                                billing_name = :name, billing_email = :email, billing_address = 'P.O. Box 120, Ghana'
                            WHERE organisation_id = :org""")
                    .param("i", interval.name()).param("m", method.name()).param("ps", firstStart)
                    .param("pe", BillingRules.periodEnd(firstStart, interval)).param("name", d.name.replace(" (", " — ").replace(")", ""))
                    .param("email", d.email("owner")).param("org", d.org).update();
            for (Map.Entry<String, String> t : tiers.entrySet()) {
                cs.sql("""
                                UPDATE subscription_item SET status = 'ACTIVE', tier_code = :tier, billed_from = :ps, trial_ends_at = NULL,
                                    cancel_at_period_end = false, grace_ends_on = NULL
                                WHERE organisation_id = :org AND sector_code = :sector""")
                        .param("tier", t.getValue()).param("ps", firstStart).param("org", d.org).param("sector", t.getKey()).update();
                cs.sql("UPDATE organisation_sector SET status = 'ACTIVE', trial_ends_at = NULL WHERE organisation_id = :org AND sector_code = :sector")
                        .param("org", d.org).param("sector", t.getKey()).update();
            }
            return null;
        });
        if (couponCode != null && !orgs.has(d, "coupon_redemption")) d.as("owner", () -> subscriptions.applyCoupon(d.org, new SubscriptionService.CouponIn(couponCode)));

        LocalDate today = AppTime.today();
        int renewal = 0;
        for (LocalDate day = periodEnd(d); day != null && !day.isAfter(today); day = periodEnd(d)) {
            LocalDate on = day;
            job.runFor(d.org, on);
            renewal++;
            Object[] inv = renewalOf(d, on);
            if (inv == null) break;
            orgs.stamp(d, "UPDATE invoice SET issued_on = :issued WHERE organisation_id = :org AND id = :id",
                    "issued", on.minusDays(BillingRules.INVOICE_DAYS_AHEAD), "org", d.org, "id", inv[0]);
            if (!on.isBefore(unpaidFrom)) continue;
            UUID id = (UUID) inv[0];
            BigDecimal due = (BigDecimal) inv[1];
            boolean failed = renewal == failedRenewal;
            if (failed) orgs.inOrganisation(d, () -> {
                ledger.failed(d.org, id, "Insufficient funds");
                return null;
            });
            OffsetDateTime paidAt = on.plusDays(failed ? 2 : 0).atTime(9, 15).atZone(AppTime.ZONE).toOffsetDateTime();
            String reference = (method == Subscription.Method.BANK_TRANSFER ? "BT-" : "PSK-") + id.toString().substring(0, 8).toUpperCase(Locale.ROOT);
            orgs.inOrganisation(d, () -> ledger.paid(d.org, id, new BillingLedger.PaymentRecord(due, "GHS", method, reference, paidAt)));
            if (failed) orgs.stamp(d, "UPDATE invoice SET attempts = 2 WHERE organisation_id = :org AND id = :id", "org", d.org, "id", id);
        }
        job.runFor(d.org, today);
    }

    /** Meridian Civil Works: Construction on Growth for its trial, ending in five days. */
    private void trial() {
        DemoContext d = packs.pilotOf("CONSTRUCTION");
        if (d == null || orgs.has(d, "invoice")) return;
        OffsetDateTime ends = AppTime.today().plusDays(5).atTime(23, 59).atZone(AppTime.ZONE).toOffsetDateTime();
        orgs.inOrganisation(d, () -> {
            ensureSubscription(d);
            cs.sql("""
                            UPDATE subscription_item SET status = 'TRIAL', tier_code = 'GROWTH', trial_ends_at = :ends, billed_from = NULL
                            WHERE organisation_id = :org AND sector_code = 'CONSTRUCTION'""")
                    .param("ends", ends).param("org", d.org).update();
            cs.sql("UPDATE organisation_sector SET status = 'TRIAL', trial_ends_at = :ends WHERE organisation_id = :org AND sector_code = 'CONSTRUCTION'")
                    .param("ends", ends).param("org", d.org).update();
            cs.sql("UPDATE subscription SET billing_email = :email WHERE organisation_id = :org").param("email", d.email("owner"))
                    .param("org", d.org).update();
            return null;
        });
    }

    /** The subscription and its lines (made by enabling a sector; the job's first run makes them for an older organisation). */
    private void ensureSubscription(DemoContext d) {
        Long n = cs.sql("SELECT count(*) FROM subscription WHERE organisation_id = :org").param("org", d.org).scalar(Long.class);
        if (n == null || n == 0) throw new IllegalStateException("No subscription for " + d.name + ": enable a sector first");
    }

    private boolean hasLine(DemoContext d, String sector) {
        return Boolean.TRUE.equals(orgs.inOrganisation(d, () -> cs.sql(
                        "SELECT count(*) > 0 FROM subscription_item WHERE organisation_id = :org AND sector_code = :s AND deleted_at IS NULL")
                .param("org", d.org).param("s", sector).scalar(Boolean.class)));
    }

    private LocalDate periodEnd(DemoContext d) {
        List<LocalDate> ends = orgs.inOrganisation(d, () -> cs.sql("SELECT period_end FROM subscription WHERE organisation_id = :org")
                .param("org", d.org).list(r -> r.getLocalDate(0)));
        return ends.isEmpty() ? null : ends.getFirst();
    }

    /** The open or paid renewal invoice of the cycle starting on {@code from}: its id and amount due. */
    private Object[] renewalOf(DemoContext d, LocalDate from) {
        return orgs.inOrganisation(d, () -> {
            var rows = cs.sql("""
                            SELECT id, amount_due FROM invoice WHERE organisation_id = :org AND kind = 'RENEWAL' AND period_start = :from
                                AND status = 'OPEN' AND deleted_at IS NULL""")
                    .param("org", d.org).param("from", from).list(r -> new Object[]{r.get(0), r.getBigDecimal(1)});
            return rows.isEmpty() ? null : rows.getFirst();
        });
    }
}
