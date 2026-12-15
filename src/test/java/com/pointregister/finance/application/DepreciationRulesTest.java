package com.pointregister.finance.application;

import com.pointregister.exception.ApiError;
import com.pointregister.finance.domain.AssetBook.Method;
import com.pointregister.finance.domain.FinanceSettings.Convention;
import com.pointregister.finance.domain.GraClassRate;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Worked examples of the depreciation engine and the finance rules, checked by hand. No Spring, no database. */
class DepreciationRulesTest {
    private static final BigDecimal SIX_K = new BigDecimal("6000.00");

    private static DepreciationRules.State laptop(LocalDate inService) {
        return new DepreciationRules.State(Method.STRAIGHT_LINE, SIX_K, BigDecimal.ZERO, 36, null, null, BigDecimal.ZERO, SIX_K, 0,
                inService, null);
    }

    @Test
    void theLaptopOfTheSpec() {
        // GH₵6,000 in service on 10 March, 3 years, no residual: 166.67 a month from March (mid-month)
        var c = DepreciationRules.chargeTo(laptop(LocalDate.parse("2026-03-10")), YearMonth.of(2026, 3), Convention.MID_MONTH, null, null);
        assertThat(c.amount()).isEqualByComparingTo("166.67");
        assertThat(c.months()).isEqualTo(1);
        assertThat(c.chargedTo()).isEqualTo(YearMonth.of(2026, 3));
        assertThat(c.nbvAfter()).isEqualByComparingTo("5833.33");
    }

    @Test
    void midMonthAndFullMonth() {
        // in service on the 16th: from the next month under mid-month, from that month under full month
        var mid = DepreciationRules.chargeTo(laptop(LocalDate.parse("2026-03-16")), YearMonth.of(2026, 3), Convention.MID_MONTH, null, null);
        assertThat(mid.none()).isTrue();
        var full = DepreciationRules.chargeTo(laptop(LocalDate.parse("2026-03-16")), YearMonth.of(2026, 3), Convention.FULL_MONTH, null, null);
        assertThat(full.amount()).isEqualByComparingTo("166.67");
        assertThat(DepreciationRules.firstMonth(LocalDate.parse("2026-03-15"), Convention.MID_MONTH)).isEqualTo(YearMonth.of(2026, 3));
    }

    @Test
    void dailyProRata() {
        // in service on 16 April (30 days): 15 days of 166.67
        var c = DepreciationRules.chargeTo(laptop(LocalDate.parse("2026-04-16")), YearMonth.of(2026, 4), Convention.DAILY, null, null);
        assertThat(c.amount()).isEqualByComparingTo("83.34");
    }

    @Test
    void aBackdatedAssetIsCaughtUpInOneLine() {
        // March closed without it: April's run charges March and April together
        var c = DepreciationRules.chargeTo(laptop(LocalDate.parse("2026-03-10")), YearMonth.of(2026, 4), Convention.MID_MONTH, null, null);
        assertThat(c.months()).isEqualTo(2);
        assertThat(c.amount()).isEqualByComparingTo("333.34");
    }

    @Test
    void theLastMonthEndsExactlyAtTheResidual() {
        var s = laptop(LocalDate.parse("2026-01-05"));
        var c = DepreciationRules.chargeTo(s, YearMonth.of(2029, 6), Convention.MID_MONTH, null, null);
        assertThat(c.months()).isEqualTo(36);
        assertThat(c.amount()).isEqualByComparingTo("6000.00");
        assertThat(c.nbvAfter()).isEqualByComparingTo("0");
        assertThat(c.finalCharge()).isTrue();
        assertThat(c.chargedTo()).isEqualTo(YearMonth.of(2028, 12));
        // nothing more after the end of its life
        var after = DepreciationRules.chargeTo(new DepreciationRules.State(Method.STRAIGHT_LINE, SIX_K, BigDecimal.ZERO, 36, null, null,
                BigDecimal.ZERO, c.nbvAfter(), 36, s.inService(), c.chargedTo()), YearMonth.of(2029, 1), Convention.MID_MONTH, null, null);
        assertThat(after.none()).isTrue();
    }

    @Test
    void reducingBalanceAndResidual() {
        // 25% a year on GH₵12,000: 250 the first month, 244.79 the next (on 11,750)
        var s = new DepreciationRules.State(Method.REDUCING_BALANCE, new BigDecimal("12000"), new BigDecimal("1000"), null,
                new BigDecimal("25"), null, BigDecimal.ZERO, new BigDecimal("12000"), 0, LocalDate.parse("2026-01-01"), null);
        var c = DepreciationRules.chargeTo(s, YearMonth.of(2026, 2), Convention.MID_MONTH, null, null);
        assertThat(c.amount()).isEqualByComparingTo("494.79");
        // never below the residual
        var low = new DepreciationRules.State(Method.REDUCING_BALANCE, new BigDecimal("12000"), new BigDecimal("1000"), null,
                new BigDecimal("25"), null, BigDecimal.ZERO, new BigDecimal("1010"), 80, LocalDate.parse("2020-01-01"), YearMonth.of(2026, 1));
        var end = DepreciationRules.chargeTo(low, YearMonth.of(2026, 3), Convention.MID_MONTH, null, null);
        assertThat(end.nbvAfter()).isEqualByComparingTo("1000");
        assertThat(end.finalCharge()).isTrue();
    }

    @Test
    void unitsOfProduction() {
        // GH₵100,000, 10,000 hours: 250 hours used this month is 2,500
        var s = new DepreciationRules.State(Method.UNITS_OF_PRODUCTION, new BigDecimal("100000"), BigDecimal.ZERO, null, null,
                new BigDecimal("10000"), BigDecimal.ZERO, new BigDecimal("100000"), 0, LocalDate.parse("2026-01-01"), null);
        var c = DepreciationRules.chargeTo(s, YearMonth.of(2026, 1), Convention.MID_MONTH, m -> new BigDecimal("250"), null);
        assertThat(c.amount()).isEqualByComparingTo("2500.00");
        assertThat(c.unitsUsedAfter()).isEqualByComparingTo("250");
        // no reading: no charge, but the month is taken
        var idle = DepreciationRules.chargeTo(s, YearMonth.of(2026, 1), Convention.MID_MONTH, m -> null, null);
        assertThat(idle.amount()).isEqualByComparingTo("0");
    }

    @Test
    void landIsNeverDepreciated() {
        var s = new DepreciationRules.State(Method.NONE, new BigDecimal("500000"), BigDecimal.ZERO, null, null, null, BigDecimal.ZERO,
                new BigDecimal("500000"), 0, LocalDate.parse("2020-01-01"), null);
        assertThat(DepreciationRules.chargeTo(s, YearMonth.of(2026, 1), Convention.MID_MONTH, null, null).none()).isTrue();
    }

    @Test
    void theMonthOfDisposalMirrorsTheConvention() {
        var s = laptop(LocalDate.parse("2026-01-05"));
        // sold on 10 March: January and February only (mid-month); sold on 20 March: March too
        assertThat(DepreciationRules.chargeTo(s, YearMonth.of(2026, 6), Convention.MID_MONTH, null, LocalDate.parse("2026-03-10")).months())
                .isEqualTo(2);
        assertThat(DepreciationRules.chargeTo(s, YearMonth.of(2026, 6), Convention.MID_MONTH, null, LocalDate.parse("2026-03-20")).months())
                .isEqualTo(3);
        assertThat(DepreciationRules.chargeTo(s, YearMonth.of(2026, 6), Convention.FULL_MONTH, null, LocalDate.parse("2026-03-20")).months())
                .isEqualTo(2);
    }

    @Test
    void financialYear() {
        assertThat(DepreciationRules.financialYear(YearMonth.of(2026, 7), 7)).isEqualTo(2026);
        assertThat(DepreciationRules.financialYear(YearMonth.of(2026, 6), 7)).isEqualTo(2025);
        assertThat(DepreciationRules.residual(new BigDecimal("6000"), new BigDecimal("10"))).isEqualByComparingTo("600");
    }

    @Test
    void graPools() {
        // Class 1 at 40%: 10,000 opening + 6,000 laptop = 16,000; allowance 6,400; closing 9,600
        var p = FinanceRules.poolYear(GraClassRate.Method.REDUCING_BALANCE, new BigDecimal("40"), new BigDecimal("10000"),
                new BigDecimal("6000"), BigDecimal.ZERO, null);
        assertThat(p.allowance()).isEqualByComparingTo("6400");
        assertThat(p.closing()).isEqualByComparingTo("9600");
        // a bus sold for 45,000 out of a 30,000 pool: a balancing charge of 15,000, nothing to allow
        var bus = FinanceRules.poolYear(GraClassRate.Method.REDUCING_BALANCE, new BigDecimal("30"), new BigDecimal("30000"),
                BigDecimal.ZERO, new BigDecimal("45000"), null);
        assertThat(bus.balancingCharge()).isEqualByComparingTo("15000");
        assertThat(bus.allowance()).isEqualByComparingTo("0");
        assertThat(bus.closing()).isEqualByComparingTo("0");
        // buildings, straight line: the per-asset allowance, never more than what is left
        var building = FinanceRules.poolYear(GraClassRate.Method.STRAIGHT_LINE, new BigDecimal("10"), new BigDecimal("5000"),
                BigDecimal.ZERO, BigDecimal.ZERO, new BigDecimal("8000"));
        assertThat(building.allowance()).isEqualByComparingTo("5000");
    }

    @Test
    void fullYearConvention() {
        // in service in August, financial year from January: a full year's charge, so January to August by August's run
        var c = DepreciationRules.chargeTo(laptop(LocalDate.parse("2026-08-20")), YearMonth.of(2026, 8), Convention.FULL_YEAR, null, null, 1);
        assertThat(c.months()).isEqualTo(8);
        assertThat(DepreciationRules.firstMonth(LocalDate.parse("2026-08-20"), Convention.FULL_YEAR, 1)).isEqualTo(YearMonth.of(2026, 1));
        // a financial year from July: in service in March 2027 counts from July 2026
        assertThat(DepreciationRules.firstMonth(LocalDate.parse("2027-03-02"), Convention.FULL_YEAR, 7)).isEqualTo(YearMonth.of(2026, 7));
        // disposed of in May 2027: nothing in the year of disposal, so the charge stops at December 2026
        var d = DepreciationRules.chargeTo(laptop(LocalDate.parse("2026-08-20")), YearMonth.of(2027, 5), Convention.FULL_YEAR, null,
                LocalDate.parse("2027-05-10"), 1);
        assertThat(d.chargedTo()).isEqualTo(YearMonth.of(2026, 12));
        assertThat(d.months()).isEqualTo(12);
        // a run for a month before the asset was in service charges nothing yet
        assertThat(DepreciationRules.chargeTo(laptop(LocalDate.parse("2026-08-20")), YearMonth.of(2026, 3), Convention.FULL_YEAR, null, null, 1)
                .none()).isTrue();
    }

    @Test
    void whatAPostedLineChargedInAYear() {
        // a catch-up of 4 months up to February: 2 of them in the year from January
        assertThat(DepreciationRules.inYear(new BigDecimal("400"), 4, YearMonth.of(2027, 2), YearMonth.of(2027, 1))).isEqualByComparingTo("200");
        assertThat(DepreciationRules.inYear(new BigDecimal("100"), 1, YearMonth.of(2027, 3), YearMonth.of(2027, 1))).isEqualByComparingTo("100");
        assertThat(DepreciationRules.inYear(new BigDecimal("100"), 1, YearMonth.of(2026, 12), YearMonth.of(2027, 1))).isEqualByComparingTo("0");
    }

    @Test
    void pfmDefaultLives() {
        assertThat(FinanceRules.pfmLifeMonths("Transport equipment")).isEqualTo(60);
        assertThat(FinanceRules.pfmLifeMonths("Buildings")).isEqualTo(600);
        assertThat(FinanceRules.pfmLifeMonths("Land")).isNull();
        assertThat(FinanceRules.pfmLifeMonths(null)).isNull();
    }

    @Test
    void graBasisPeriodRepairsAndSmallPools() {
        var rb = GraClassRate.Method.REDUCING_BALANCE;
        // half a basis period (182 days): 40% of 10,000 × 182 / 365
        var half = FinanceRules.poolYear(rb, new BigDecimal("40"), new BigDecimal("10000"), BigDecimal.ZERO, BigDecimal.ZERO, null,
                new FinanceRules.PoolExtras(182, BigDecimal.ZERO, null, null, false));
        assertThat(half.allowance()).isEqualByComparingTo("1994.52");
        // repairs of 800 against a 5% limit of 10,000: 500 deductible, 300 joins the pool
        var rep = FinanceRules.poolYear(rb, new BigDecimal("40"), new BigDecimal("10000"), BigDecimal.ZERO, BigDecimal.ZERO, null,
                new FinanceRules.PoolExtras(365, new BigDecimal("800"), new BigDecimal("5"), null, false));
        assertThat(rep.repairsDeductible()).isEqualByComparingTo("500");
        assertThat(rep.repairsAdded()).isEqualByComparingTo("300");
        assertThat(rep.allowance()).isEqualByComparingTo("4120");
        // a pool below GHS 500 is allowed in full
        var small = FinanceRules.poolYear(rb, new BigDecimal("40"), new BigDecimal("400"), BigDecimal.ZERO, BigDecimal.ZERO, null,
                new FinanceRules.PoolExtras(365, BigDecimal.ZERO, null, new BigDecimal("500"), false));
        assertThat(small.allowance()).isEqualByComparingTo("400");
        assertThat(small.note()).isEqualTo("SMALL_POOL");
        assertThat(small.closing()).isEqualByComparingTo("0");
        // every asset gone by the year's end: what is left is allowed
        var empty = FinanceRules.poolYear(rb, new BigDecimal("30"), new BigDecimal("20000"), BigDecimal.ZERO, new BigDecimal("5000"), null,
                new FinanceRules.PoolExtras(365, BigDecimal.ZERO, null, new BigDecimal("500"), true));
        assertThat(empty.allowance()).isEqualByComparingTo("15000");
        assertThat(empty.note()).isEqualTo("POOL_EMPTIED");
        // a balancing charge: the pool is emptied (no repairs deductible), and the repairs added first reduce the charge
        var sold = FinanceRules.poolYear(rb, new BigDecimal("30"), new BigDecimal("30000"), BigDecimal.ZERO, new BigDecimal("45000"), null,
                new FinanceRules.PoolExtras(365, new BigDecimal("4000"), new BigDecimal("5"), new BigDecimal("500"), false));
        assertThat(sold.repairsDeductible()).isEqualByComparingTo("0");
        assertThat(sold.repairsAdded()).isEqualByComparingTo("4000");
        assertThat(sold.balancingCharge()).isEqualByComparingTo("11000");
        assertThat(sold.allowance()).isEqualByComparingTo("0");
        assertThat(sold.closing()).isEqualByComparingTo("0");
        // repairs larger than the charge: what is left of them is a pool again
        var more = FinanceRules.poolYear(rb, new BigDecimal("30"), new BigDecimal("1000"), BigDecimal.ZERO, new BigDecimal("1500"), null,
                new FinanceRules.PoolExtras(365, new BigDecimal("2500"), new BigDecimal("5"), null, false));
        assertThat(more.balancingCharge()).isEqualByComparingTo("0");
        assertThat(more.allowance()).isEqualByComparingTo("600");
        assertThat(more.closing()).isEqualByComparingTo("1400");
        // an addition to a capped car joins the pool only up to the cap
        var cap = new BigDecimal("100000");
        assertThat(FinanceRules.cappedAddition(new BigDecimal("95000"), new BigDecimal("15000"), new BigDecimal("15000"), cap))
                .isEqualByComparingTo("15000");
        assertThat(FinanceRules.cappedAddition(new BigDecimal("110000"), new BigDecimal("20000"), new BigDecimal("20000"), cap))
                .isEqualByComparingTo("10000");
        assertThat(FinanceRules.cappedAddition(new BigDecimal("130000"), new BigDecimal("10000"), new BigDecimal("10000"), cap))
                .isEqualByComparingTo("0");
        // a later addition after the year's end is not counted twice: 120,000 now, 5,000 this year and 10,000 next
        assertThat(FinanceRules.cappedAddition(new BigDecimal("120000"), new BigDecimal("15000"), new BigDecimal("5000"), cap))
                .isEqualByComparingTo("0");
        assertThat(FinanceRules.cappedAddition(new BigDecimal("50000"), BigDecimal.ZERO, new BigDecimal("5000"), null)).isEqualByComparingTo("5000");
        // the business share of a cost, and the limits of a basis period and a share
        assertThat(FinanceRules.businessShare(new BigDecimal("10000"), new BigDecimal("60"))).isEqualByComparingTo("6000");
        assertThat(FinanceRules.businessShare(new BigDecimal("10000"), null)).isEqualByComparingTo("10000");
        assertThatThrownBy(() -> FinanceRules.basisDays(0)).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> FinanceRules.businessUsePercent(new BigDecimal("101"))).isInstanceOf(ApiError.class);
    }

    @Test
    void revaluationRules() {
        // up by 50,000 with nothing expensed before: all to the surplus
        var up = FinanceRules.revalue(new BigDecimal("200000"), new BigDecimal("250000"), BigDecimal.ZERO, BigDecimal.ZERO);
        assertThat(up.toSurplus()).isEqualByComparingTo("50000");
        assertThat(up.toIncome()).isEqualByComparingTo("0");
        // down by 70,000 with 50,000 of surplus: 50,000 off the surplus, 20,000 expensed
        var down = FinanceRules.revalue(new BigDecimal("250000"), new BigDecimal("180000"), new BigDecimal("50000"), BigDecimal.ZERO);
        assertThat(down.toSurplus()).isEqualByComparingTo("-50000");
        assertThat(down.toIncome()).isEqualByComparingTo("-20000");
        assertThat(down.expensedAfter()).isEqualByComparingTo("20000");
        // back up by 30,000: 20,000 reverses the expense, 10,000 to the surplus
        var back = FinanceRules.revalue(new BigDecimal("180000"), new BigDecimal("210000"), BigDecimal.ZERO, new BigDecimal("20000"));
        assertThat(back.toIncome()).isEqualByComparingTo("20000");
        assertThat(back.toSurplus()).isEqualByComparingTo("10000");
    }

    @Test
    void impairmentAndItsReversal() {
        assertThat(FinanceRules.impairmentLoss(new BigDecimal("10000"), new BigDecimal("7000"))).isEqualByComparingTo("3000");
        assertThat(code(() -> FinanceRules.impairmentLoss(new BigDecimal("10000"), new BigDecimal("12000")))).isEqualTo("IMPAIRMENT_INVALID");
        // impaired by 3,000 (nbv 7,000): back to at most the value without the impairment, never more than the 3,000
        assertThat(FinanceRules.reversal(new BigDecimal("3000"), new BigDecimal("3000"), new BigDecimal("7000"), new BigDecimal("10000")))
                .isEqualByComparingTo("3000");
        // later depreciated: on 6,000 now, the unimpaired value 8,500 (more depreciation on the bigger base) caps it at 2,500
        assertThat(FinanceRules.reversal(new BigDecimal("2500"), new BigDecimal("3000"), new BigDecimal("6000"), new BigDecimal("8500")))
                .isEqualByComparingTo("2500");
        assertThat(code(() -> FinanceRules.reversal(new BigDecimal("2500.01"), new BigDecimal("3000"), new BigDecimal("6000"),
                new BigDecimal("8500")))).isEqualTo("REVERSAL_INVALID");
    }

    private static String code(Runnable r) {
        try {
            r.run();
        } catch (ApiError e) {
            return e.getDetails();
        }
        throw new AssertionError("no ApiError");
    }
}
