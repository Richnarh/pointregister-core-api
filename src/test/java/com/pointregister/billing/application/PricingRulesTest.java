package com.pointregister.billing.application;

import com.pointregister.billing.domain.Subscription;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The pricing changes' arithmetic: agreed prices, the asset grace, the founding offer's cycles and label, one-off charges. */
class PricingRulesTest {
    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    private static BillingRules.LineDraft line(String sector, String price, String discount, boolean agreed) {
        return new BillingRules.LineDraft(UUID.randomUUID(), sector, "ENTERPRISE", sector, LocalDate.of(2026, 1, 1), LocalDate.of(2026, 2, 1),
                d(price), 31, 31, d(discount), false, agreed);
    }

    @Test
    void an_agreed_price_takes_no_percent_coupon() {
        var coupon = new BillingRules.CouponTerms("FOUNDING30", d("30"), null, Set.of());
        var p = BillingRules.price(List.of(line("HEALTH", "900.00", "0", true), line("FLEET", "400.00", "10", false)), coupon, List.of(), null);
        // the agreed line as agreed; the list line 400 - 10% = 360, less 30% = 252
        assertThat(p.lines().get(0).amount()).isEqualByComparingTo("900.00");
        assertThat(p.lines().get(0).couponDiscount()).isEqualByComparingTo("0");
        assertThat(p.lines().get(1).amount()).isEqualByComparingTo("252.00");
        assertThat(p.total()).isEqualByComparingTo("1152.00");
    }

    @Test
    void an_amount_off_leaves_agreed_lines_out_of_its_reach() {
        var coupon = new BillingRules.CouponTerms("TAKE500", null, d("500.00"), Set.of());
        var p = BillingRules.price(List.of(line("HEALTH", "900.00", "0", true), line("FLEET", "300.00", "0", false)), coupon, List.of(), null);
        // only the 300 of the list line can be taken off
        assertThat(p.couponTotal()).isEqualByComparingTo("300.00");
        assertThat(p.total()).isEqualByComparingTo("900.00");
    }

    @Test
    void an_agreement_allowing_discounts_prices_as_the_list_does() {
        var coupon = new BillingRules.CouponTerms("PUBLIC15", d("15"), null, Set.of());
        var p = BillingRules.price(List.of(line("PUBLIC_SECTOR", "1000.00", "0", false)), coupon, List.of(), null);
        assertThat(p.total()).isEqualByComparingTo("850.00");
    }

    @Test
    void the_asset_grace_rounds_down() {
        assertThat(BillingRules.assetCeiling(500, 10)).isEqualTo(550);
        assertThat(BillingRules.assetCeiling(5000, 10)).isEqualTo(5500);
        assertThat(BillingRules.assetCeiling(50, 10)).isEqualTo(55);
        assertThat(BillingRules.assetCeiling(25, 10)).isEqualTo(27);
        assertThat(BillingRules.assetCeiling(500, 0)).isEqualTo(500);
        assertThat(BillingRules.assetCeiling(500, -5)).isEqualTo(500);
    }

    @Test
    void the_founding_offer_lasts_twelve_months_or_one_year() {
        assertThat(BillingRules.couponCycles(12, Subscription.Interval.MONTHLY)).isEqualTo(12);
        assertThat(BillingRules.couponCycles(12, Subscription.Interval.YEARLY)).isEqualTo(1);
        assertThat(BillingRules.couponCycles(3, Subscription.Interval.YEARLY)).isEqualTo(1);
        assertThat(BillingRules.couponCycles(13, Subscription.Interval.YEARLY)).isEqualTo(2);
        assertThat(BillingRules.couponCycles(null, Subscription.Interval.YEARLY)).isNull();
    }

    @Test
    void the_coupon_reads_with_its_month() {
        String desc = "Founding customer: 30% off for 12 months";
        assertThat(BillingRules.couponLabel("FOUNDING30", desc, d("30"), null, null, "REPEATING", 12, 10, Subscription.Interval.MONTHLY))
                .isEqualTo("Founding customer, 30% off (month 3 of 12)");
        assertThat(BillingRules.couponLabel("FOUNDING30", desc, d("30.00"), null, null, "REPEATING", 12, 12, Subscription.Interval.MONTHLY))
                .isEqualTo("Founding customer, 30% off (month 1 of 12)");
        assertThat(BillingRules.couponLabel("FOUNDING30", desc, d("30"), null, null, "REPEATING", 1, 1, Subscription.Interval.YEARLY))
                .isEqualTo("Founding customer, 30% off (year 1 of 1)");
        // a proration (no cycle spent) and a ONCE coupon have no month
        assertThat(BillingRules.couponLabel("FOUNDING30", desc, d("30"), null, null, "REPEATING", 12, null, Subscription.Interval.MONTHLY))
                .isEqualTo("Founding customer, 30% off");
        assertThat(BillingRules.couponLabel("TAKE100", null, null, d("100"), "GHS", "ONCE", null, null, Subscription.Interval.MONTHLY))
                .isEqualTo("TAKE100, GHS 100.00 off");
    }

    @Test
    void one_off_charges_are_taxed_on_their_taxable_lines_only() {
        var setup = new BillingRules.ManualLine("SETUP_IMPORT", "Setup", d("1"), d("1200.00"), d("0"), true);
        var labels = new BillingRules.ManualLine("QR_LABELS", "Labels", d("250"), d("6.50"), d("125.00"), true);
        var custom = new BillingRules.ManualLine("CUSTOM_WORK", "Report", d("1"), d("1000.00"), d("0"), false);
        var p = BillingRules.priceManual(List.of(setup, labels, custom), List.of(new BillingRules.Tax("VAT", d("15"))));
        assertThat(labels.gross()).isEqualByComparingTo("1625.00");
        assertThat(labels.amount()).isEqualByComparingTo("1500.00");
        assertThat(p.subtotal()).isEqualByComparingTo("3825.00");
        assertThat(p.discountTotal()).isEqualByComparingTo("125.00");
        // 15% of 2,700 (the custom work is not taxed)
        assertThat(p.taxTotal()).isEqualByComparingTo("405.00");
        assertThat(p.total()).isEqualByComparingTo("4105.00");
        assertThatThrownBy(() -> BillingRules.priceManual(List.of(new BillingRules.ManualLine("X", "x", d("1"), d("10"), d("11"), true)), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void agreements_overlap_when_they_share_a_day() {
        LocalDate jan1 = LocalDate.of(2027, 1, 1);
        LocalDate dec31 = LocalDate.of(2027, 12, 31);
        assertThat(BillingRules.overlaps(jan1, dec31, dec31, null)).isTrue();
        assertThat(BillingRules.overlaps(jan1, dec31, dec31.plusDays(1), null)).isFalse();
        assertThat(BillingRules.overlaps(jan1, null, LocalDate.of(2030, 1, 1), LocalDate.of(2030, 2, 1))).isTrue();
        assertThat(BillingRules.overlaps(LocalDate.of(2028, 1, 1), null, jan1, dec31)).isFalse();
    }

    @Test
    void a_bot_fills_the_honeypot_or_sends_too_fast() {
        assertThat(EnquiryService.looksLikeBot("http://spam", 60_000L)).isTrue();
        assertThat(EnquiryService.looksLikeBot(null, 1_000L)).isTrue();
        assertThat(EnquiryService.looksLikeBot("", 10_000L)).isFalse();
        assertThat(EnquiryService.looksLikeBot(null, 3_000L)).isFalse();
        assertThat(EnquiryService.looksLikeBot(null, null)).isFalse();
    }
}
