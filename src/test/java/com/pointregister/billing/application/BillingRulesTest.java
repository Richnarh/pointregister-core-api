package com.pointregister.billing.application;

import com.pointregister.billing.domain.Subscription;
import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BillingRulesTest {
    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    private static BillingRules.LineDraft line(String sector, String price, int days, int periodDays, String discount, boolean credit) {
        return new BillingRules.LineDraft(UUID.randomUUID(), sector, "GROWTH", sector, LocalDate.of(2026, 1, 1), LocalDate.of(2026, 2, 1),
                d(price), days, periodDays, d(discount), credit);
    }

    @Test
    void periodsFollowTheCalendar() {
        assertThat(BillingRules.periodEnd(LocalDate.of(2026, 1, 31), Subscription.Interval.MONTHLY)).isEqualTo(LocalDate.of(2026, 2, 28));
        assertThat(BillingRules.periodEnd(LocalDate.of(2028, 1, 31), Subscription.Interval.MONTHLY)).isEqualTo(LocalDate.of(2028, 2, 29));
        assertThat(BillingRules.periodEnd(LocalDate.of(2028, 2, 29), Subscription.Interval.YEARLY)).isEqualTo(LocalDate.of(2029, 2, 28));
        assertThat(BillingRules.days(LocalDate.of(2026, 2, 1), LocalDate.of(2026, 3, 1))).isEqualTo(28);
        assertThat(BillingRules.days(LocalDate.of(2028, 2, 1), LocalDate.of(2028, 3, 1))).isEqualTo(29);
        assertThat(BillingRules.days(LocalDate.of(2026, 4, 1), LocalDate.of(2026, 5, 1))).isEqualTo(30);
        assertThat(BillingRules.days(LocalDate.of(2026, 5, 2), LocalDate.of(2026, 5, 1))).isZero();
    }

    @Test
    void prorationIsByWholeDaysRoundedHalfUp() {
        // 10 of 31 days of 300.00 = 96.774... → 96.77
        assertThat(BillingRules.prorate(d("300.00"), 10, 31)).isEqualByComparingTo("96.77");
        // 15 of 28 days of 100.00 = 53.571... → 53.57; of 29 days = 51.724... → 51.72; of 30 = 50.00
        assertThat(BillingRules.prorate(d("100.00"), 15, 28)).isEqualByComparingTo("53.57");
        assertThat(BillingRules.prorate(d("100.00"), 15, 29)).isEqualByComparingTo("51.72");
        assertThat(BillingRules.prorate(d("100.00"), 15, 30)).isEqualByComparingTo("50.00");
        // 1 of 3 days of 0.05 = 0.01666 → 0.02 (half up), never below zero, never above the whole
        assertThat(BillingRules.prorate(d("0.05"), 1, 3)).isEqualByComparingTo("0.02");
        assertThat(BillingRules.prorate(d("100.00"), 0, 30)).isEqualByComparingTo("0.00");
        assertThat(BillingRules.prorate(d("100.00"), 40, 30)).isEqualByComparingTo("100.00");
        // a whole leap year: 366 of 366
        assertThat(BillingRules.prorate(d("1200.00"), 366, 366)).isEqualByComparingTo("1200.00");
        assertThat(BillingRules.prorate(d("1200.00"), 183, 366)).isEqualByComparingTo("600.00");
    }

    @Test
    void theDearestPaidLinePaysInFullAndTheOthersStepDown() {
        Map<String, BigDecimal> prices = new LinkedHashMap<>();
        prices.put("FLEET", d("150"));
        prices.put("EDUCATION", d("400"));
        prices.put("HEALTHCARE", d("250"));
        prices.put("LAND", d("100"));
        prices.put("AGRICULTURE", d("100"));
        Map<String, Integer> ranks = BillingRules.ranks(prices);
        assertThat(ranks).containsEntry("EDUCATION", 0).containsEntry("HEALTHCARE", 1).containsEntry("FLEET", 2)
                // equal prices: by code
                .containsEntry("AGRICULTURE", 3).containsEntry("LAND", 4);
        List<BigDecimal> steps = BillingRules.steps("10,15,20");
        assertThat(BillingRules.discountPercent(0, steps)).isEqualByComparingTo("0");
        assertThat(BillingRules.discountPercent(1, steps)).isEqualByComparingTo("10");
        assertThat(BillingRules.discountPercent(2, steps)).isEqualByComparingTo("15");
        assertThat(BillingRules.discountPercent(3, steps)).isEqualByComparingTo("20");
        assertThat(BillingRules.discountPercent(7, steps)).isEqualByComparingTo("20");
        assertThat(BillingRules.discountPercent(3, List.of())).isEqualByComparingTo("0");
    }

    @Test
    void discountStepsAreCheckedPercents() {
        assertThat(BillingRules.steps(" 10, 15 ,20 ")).containsExactly(d("10"), d("15"), d("20"));
        assertThat(BillingRules.steps("")).isEmpty();
        assertThatThrownBy(() -> BillingRules.steps("10,abc")).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> BillingRules.steps("10,101")).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> BillingRules.steps("-5")).isInstanceOf(ApiError.class);
    }

    @Test
    void theDoneWhenExampleTwoSectorsWithTheSecondSectorDiscount() {
        // Education on Growth (GHS 400) and Fleet on Starter (GHS 150), a whole month: Fleet gets 10% off
        BillingRules.Priced p = BillingRules.price(List.of(line("EDUCATION", "400.00", 31, 31, "0", false),
                line("FLEET", "150.00", 31, 31, "10", false)), null, List.of(), BigDecimal.ZERO);
        assertThat(p.subtotal()).isEqualByComparingTo("550.00");
        assertThat(p.discountTotal()).isEqualByComparingTo("15.00");
        assertThat(p.lines().get(1).amount()).isEqualByComparingTo("135.00");
        assertThat(p.total()).isEqualByComparingTo("535.00");
        assertThat(p.amountDue()).isEqualByComparingTo("535.00");
    }

    @Test
    void couponComesAfterTheDiscountAndTaxesLast() {
        BillingRules.CouponTerms tenPercent = new BillingRules.CouponTerms("SAVE10", d("10"), null, Set.of());
        List<BillingRules.Tax> vat = List.of(new BillingRules.Tax("VAT", d("15")), new BillingRules.Tax("NHIL", d("2.5")));
        BillingRules.Priced p = BillingRules.price(List.of(line("EDUCATION", "400.00", 30, 30, "0", false),
                line("FLEET", "150.00", 30, 30, "10", false)), tenPercent, vat, BigDecimal.ZERO);
        // Education 400 → coupon 40 → 360; Fleet 150 → discount 15 → 135 → coupon 13.50 → 121.50
        assertThat(p.lines().get(0).couponDiscount()).isEqualByComparingTo("40.00");
        assertThat(p.lines().get(1).couponDiscount()).isEqualByComparingTo("13.50");
        assertThat(p.couponTotal()).isEqualByComparingTo("53.50");
        // taxed on 481.50: VAT 72.225 → 72.23, NHIL 12.0375 → 12.04
        assertThat(p.taxes()).extracting(BillingRules.TaxLine::amount).containsExactly(d("72.23"), d("12.04"));
        assertThat(p.total()).isEqualByComparingTo("565.77");
    }

    @Test
    void aCouponForSomeSectorsLeavesTheOthersAndAnAmountCouponIsCapped() {
        BillingRules.CouponTerms fleetOnly = new BillingRules.CouponTerms("FLEET50", d("50"), null, Set.of("FLEET"));
        BillingRules.Priced p = BillingRules.price(List.of(line("EDUCATION", "400.00", 30, 30, "0", false),
                line("FLEET", "100.00", 30, 30, "0", false)), fleetOnly, List.of(), BigDecimal.ZERO);
        assertThat(p.lines().get(0).couponDiscount()).isEqualByComparingTo("0.00");
        assertThat(p.lines().get(1).couponDiscount()).isEqualByComparingTo("50.00");
        assertThat(p.total()).isEqualByComparingTo("450.00");

        BillingRules.CouponTerms big = new BillingRules.CouponTerms("BIG", null, d("1000.00"), Set.of());
        BillingRules.Priced q = BillingRules.price(List.of(line("FLEET", "100.00", 30, 30, "0", false)), big, List.of(), BigDecimal.ZERO);
        assertThat(q.couponTotal()).isEqualByComparingTo("100.00");
        assertThat(q.total()).isEqualByComparingTo("0.00");
        assertThat(q.amountDue()).isEqualByComparingTo("0.00");
    }

    @Test
    void anUpgradeCreditsTheUnusedOldTierAndChargesTheNew() {
        // 10 days left of 30: Starter 150 at 10% off credited, Growth 300 at 10% off charged
        BillingRules.Priced p = BillingRules.price(List.of(line("FLEET", "150.00", 10, 30, "10", true),
                line("FLEET", "300.00", 10, 30, "10", false)), null, List.of(), BigDecimal.ZERO);
        assertThat(p.lines().get(0).amount()).isEqualByComparingTo("-45.00");
        assertThat(p.lines().get(1).amount()).isEqualByComparingTo("90.00");
        assertThat(p.total()).isEqualByComparingTo("45.00");
        // a coupon never applies to a credit
        BillingRules.Priced c = BillingRules.price(List.of(line("FLEET", "150.00", 10, 30, "0", true)),
                new BillingRules.CouponTerms("X", d("50"), null, Set.of()), List.of(), BigDecimal.ZERO);
        assertThat(c.lines().getFirst().couponDiscount()).isEqualByComparingTo("0.00");
        assertThat(c.total()).isEqualByComparingTo("-50.00");
        assertThat(c.amountDue()).isEqualByComparingTo("0.00");
    }

    @Test
    void creditIsTakenOffWhatIsDue() {
        BillingRules.Priced p = BillingRules.price(List.of(line("FLEET", "100.00", 30, 30, "0", false)), null, List.of(), d("30.00"));
        assertThat(p.creditApplied()).isEqualByComparingTo("30.00");
        assertThat(p.amountDue()).isEqualByComparingTo("70.00");
        BillingRules.Priced all = BillingRules.price(List.of(line("FLEET", "100.00", 30, 30, "0", false)), null, List.of(), d("500.00"));
        assertThat(all.creditApplied()).isEqualByComparingTo("100.00");
        assertThat(all.amountDue()).isEqualByComparingTo("0.00");
    }

    @Test
    void failedChargesAreRetriedOnDaysOneThreeAndFive() {
        LocalDate due = LocalDate.of(2026, 3, 1);
        assertThat(BillingRules.nextAttempt(due, 0)).isEqualTo(due);
        assertThat(BillingRules.nextAttempt(due, 1)).isEqualTo(LocalDate.of(2026, 3, 2));
        assertThat(BillingRules.nextAttempt(due, 2)).isEqualTo(LocalDate.of(2026, 3, 4));
        assertThat(BillingRules.nextAttempt(due, 3)).isEqualTo(LocalDate.of(2026, 3, 6));
        assertThat(BillingRules.nextAttempt(due, 4)).isNull();
    }

    @Test
    void aLateFirstChargeSpacesItsRetriesFromTheDayItWasMade() {
        LocalDate due = LocalDate.of(2026, 3, 1);
        // on time: the retry days after the due date
        assertThat(BillingRules.nextAttempt(due, 1, due)).isEqualTo(LocalDate.of(2026, 3, 2));
        // the first charge ten days late: the retries follow it (1, then 2, then 2 days apart), never on the same day
        LocalDate late = LocalDate.of(2026, 3, 11);
        assertThat(BillingRules.nextAttempt(due, 1, late)).isEqualTo(LocalDate.of(2026, 3, 12));
        assertThat(BillingRules.nextAttempt(due, 2, LocalDate.of(2026, 3, 12))).isEqualTo(LocalDate.of(2026, 3, 14));
        assertThat(BillingRules.nextAttempt(due, 3, LocalDate.of(2026, 3, 14))).isEqualTo(LocalDate.of(2026, 3, 16));
        assertThat(BillingRules.nextAttempt(due, 4, LocalDate.of(2026, 3, 16))).isNull();
    }

    @Test
    void anAmountCouponForSomeSectorsComesOffTheirLinesOnly() {
        BillingRules.CouponTerms schools = new BillingRules.CouponTerms("SCHOOLS100", null, d("100.00"), Set.of("EDUCATION"));
        // no Education line: nothing off
        BillingRules.Priced fleet = BillingRules.price(List.of(line("FLEET", "150.00", 30, 30, "0", false)), schools, List.of(), BigDecimal.ZERO);
        assertThat(fleet.couponTotal()).isEqualByComparingTo("0.00");
        assertThat(fleet.total()).isEqualByComparingTo("150.00");
        // an Education line of 60: at most 60 off
        BillingRules.Priced small = BillingRules.price(List.of(line("EDUCATION", "60.00", 30, 30, "0", false),
                line("FLEET", "150.00", 30, 30, "0", false)), schools, List.of(), BigDecimal.ZERO);
        assertThat(small.couponTotal()).isEqualByComparingTo("60.00");
        assertThat(small.total()).isEqualByComparingTo("150.00");
    }

    @Test
    void anUnusedTimeCreditIsWhatWasPaidForTheDaysLeft() {
        // paid 90.00 for 30 days (after discount and coupon); 10 days left: 30.00 back, no coupon or discount on it again
        BillingRules.Priced p = BillingRules.price(List.of(line("FLEET", "90.00", 10, 30, "0", true)),
                new BillingRules.CouponTerms("HALF", d("50"), null, Set.of()), List.of(), BigDecimal.ZERO);
        assertThat(p.lines().getFirst().amount()).isEqualByComparingTo("-30.00");
    }

    @Test
    void limitsWarnAtNinetyPercentAndBlockAtTheLimit() {
        assertThat(BillingRules.nearLimit(449, 500L)).isFalse();
        assertThat(BillingRules.nearLimit(450, 500L)).isTrue();
        assertThat(BillingRules.atLimit(499, 500L)).isFalse();
        assertThat(BillingRules.atLimit(500, 500L)).isTrue();
        assertThat(BillingRules.nearLimit(1_000_000, null)).isFalse();
        assertThat(BillingRules.atLimit(1_000_000, null)).isFalse();
    }

    private static PriceBook.Tier tier(String code, int order, int keys, int endpoints, int rate) {
        return new PriceBook.Tier(code, code, null, 1024, List.of(), false, order, true, keys, endpoints, rate);
    }

    @Test
    void api_allowance_is_the_best_of_the_tiers_in_use_each_limit_on_its_own() {
        assertThat(BillingRules.apiAllowance(List.of())).isEqualTo(BillingRules.ApiAllowance.NONE);
        var a = BillingRules.apiAllowance(List.of(tier("STARTER", 20, 0, 0, 0), tier("GROWTH", 30, 2, 2, 120),
                tier("ODD", 35, 1, 5, 60)));
        assertThat(a).isEqualTo(new BillingRules.ApiAllowance(2, 5, 120));
    }

    @Test
    void the_tier_offered_is_the_first_that_allows_what_is_needed() {
        var tiers = List.of(tier("ENTERPRISE", 40, 20, 20, 600), tier("STARTER", 20, 0, 0, 0), tier("GROWTH", 30, 2, 2, 120));
        assertThat(BillingRules.tierAllowing(tiers, PriceBook.Tier::apiKeyLimit, 1)).isEqualTo("GROWTH");
        assertThat(BillingRules.tierAllowing(tiers, PriceBook.Tier::apiKeyLimit, 3)).isEqualTo("ENTERPRISE");
        assertThat(BillingRules.tierAllowing(tiers, PriceBook.Tier::apiRateLimit, 601)).isNull();
    }

    @Test
    void api_allowances_on_a_tier_are_bounded() {
        BillingRules.apiAllowance(null, 1000, "x");
        BillingRules.apiAllowance(0, 1000, "x");
        assertThatThrownBy(() -> BillingRules.apiAllowance(-1, 1000, "x")).isInstanceOfSatisfying(ApiError.class,
                e -> assertThat(e.getDetails()).isEqualTo("TIER_INVALID"));
        assertThatThrownBy(() -> BillingRules.apiAllowance(601, 600, "x")).isInstanceOf(ApiError.class);
    }
}
