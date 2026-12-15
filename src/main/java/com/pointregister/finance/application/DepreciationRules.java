package com.pointregister.finance.application;

import com.pointregister.finance.domain.AssetBook;
import com.pointregister.finance.domain.FinanceSettings;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.function.Function;

/**
 * The depreciation engine (no database): what an asset's accounting book is charged, month by month.
 * <ul>
 *   <li>Straight line: what is left to depreciate (net book value − residual) over the months left of its life, so a
 *       change of estimate or a revaluation applies from then on and nothing is restated.</li>
 *   <li>Reducing balance: net book value at the start of the month × annual rate ÷ 12, never below the residual.</li>
 *   <li>Units of production: what is left × units used this month ÷ units left (meter readings).</li>
 *   <li>None (land, assets under construction, heritage): nothing.</li>
 * </ul>
 * The convention decides the first month (mid-month: in service on or before the 15th counts the month; full month:
 * the month counts; daily: a share by days) and mirrors it for the month of disposal. Full year (the Ghana public
 * sector's policy): a full year's charge in the financial year of acquisition (from its first month) and none in the
 * year of disposal (what that year's runs charged is written back when it is disposed of, {@link FinanceLedger}). Each month's charge is rounded
 * to the pesewa, and the last month takes whatever is left, so the asset ends exactly at its residual value.
 */
public final class DepreciationRules {
    static final BigDecimal TWELVE = BigDecimal.valueOf(12);
    static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private DepreciationRules() {
    }

    /** What the engine needs of an asset's book. {@code depreciatedTo}: the last month charged, null before the first. */
    public record State(AssetBook.Method method, BigDecimal cost, BigDecimal residual, Integer lifeMonths, BigDecimal annualRate,
                        BigDecimal totalUnits, BigDecimal unitsUsed, BigDecimal nbv, int monthsCharged, LocalDate inService,
                        YearMonth depreciatedTo) {
    }

    /**
     * The charge for the months from the next one not charged up to {@code upTo}: the amount, how many months (more than
     * one: a catch-up), the units used, whether it reached the residual value (the final charge), and the state after.
     */
    public record Charge(BigDecimal amount, int months, BigDecimal units, boolean finalCharge, BigDecimal nbvAfter, int monthsChargedAfter,
                         BigDecimal unitsUsedAfter, YearMonth chargedTo) {
        public boolean none() {
            return months == 0;
        }
    }

    /** The first month charged for an asset in service on {@code inService} (a financial year from January). */
    public static YearMonth firstMonth(LocalDate inService, FinanceSettings.Convention convention) {
        return firstMonth(inService, convention, 1);
    }

    /** As above, for a financial year starting in {@code fyStartMonth}: under the full-year convention, the year's first month. */
    public static YearMonth firstMonth(LocalDate inService, FinanceSettings.Convention convention, int fyStartMonth) {
        YearMonth m = YearMonth.from(inService);
        if (convention == FinanceSettings.Convention.FULL_YEAR) return yearStart(m, fyStartMonth);
        return convention == FinanceSettings.Convention.MID_MONTH && inService.getDayOfMonth() > 15 ? m.plusMonths(1) : m;
    }

    /** The first month of the financial year a month falls in. */
    public static YearMonth yearStart(YearMonth m, int fyStartMonth) {
        return YearMonth.of(financialYear(m, fyStartMonth), fyStartMonth);
    }

    /** As {@link #chargeTo(State, YearMonth, FinanceSettings.Convention, Function, LocalDate, int)} with a financial year from January. */
    public static Charge chargeTo(State s, YearMonth upTo, FinanceSettings.Convention convention, Function<YearMonth, BigDecimal> unitsIn,
                                  LocalDate disposedOn) {
        return chargeTo(s, upTo, convention, unitsIn, disposedOn, 1);
    }

    /**
     * Charges the months not yet charged, up to {@code upTo} (and, when it is disposed of, up to the disposal under the
     * convention). {@code unitsIn} gives the units used in a month (units of production only). Nothing to charge: a
     * charge of 0 months.
     */
    public static Charge chargeTo(State s, YearMonth upTo, FinanceSettings.Convention convention, Function<YearMonth, BigDecimal> unitsIn,
                                  LocalDate disposedOn, int fyStartMonth) {
        YearMonth none = s.depreciatedTo();
        if (s.inService() == null || s.method() == AssetBook.Method.NONE || s.method() == AssetBook.Method.POOL) {
            return new Charge(BigDecimal.ZERO, 0, BigDecimal.ZERO, false, s.nbv(), s.monthsCharged(), s.unitsUsed(), none);
        }
        // full year: the year's charge starts at the year's first month, but not before the asset is in service
        if (convention == FinanceSettings.Convention.FULL_YEAR && upTo.isBefore(YearMonth.from(s.inService()))) {
            return new Charge(BigDecimal.ZERO, 0, BigDecimal.ZERO, false, s.nbv(), s.monthsCharged(), s.unitsUsed(), none);
        }
        YearMonth first = firstMonth(s.inService(), convention, fyStartMonth);
        YearMonth from = s.depreciatedTo() == null ? first : s.depreciatedTo().plusMonths(1);
        if (from.isBefore(first)) from = first;
        YearMonth last = upTo;
        if (disposedOn != null) {
            YearMonth dm = YearMonth.from(disposedOn);
            // the month of disposal: mid-month charges it when held past the 15th; full month never; daily by days
            boolean chargeDisposalMonth = switch (convention) {
                case MID_MONTH -> disposedOn.getDayOfMonth() > 15;
                case FULL_MONTH, FULL_YEAR -> false;
                case DAILY -> true;
            };
            // full year: nothing in the financial year of disposal
            YearMonth stop = convention == FinanceSettings.Convention.FULL_YEAR ? yearStart(dm, fyStartMonth).minusMonths(1)
                    : chargeDisposalMonth ? dm : dm.minusMonths(1);
            if (stop.isBefore(last)) last = stop;
        }
        BigDecimal nbv = s.nbv();
        BigDecimal residual = s.residual() == null ? BigDecimal.ZERO : s.residual();
        BigDecimal unitsUsed = s.unitsUsed() == null ? BigDecimal.ZERO : s.unitsUsed();
        int charged = s.monthsCharged();
        BigDecimal total = BigDecimal.ZERO;
        BigDecimal units = BigDecimal.ZERO;
        int months = 0;
        boolean fin = false;
        YearMonth to = s.depreciatedTo();
        for (YearMonth m = from; !m.isAfter(last); m = m.plusMonths(1)) {
            BigDecimal left = nbv.subtract(residual);
            if (left.signum() <= 0) {
                fin = true;
                break;
            }
            BigDecimal monthUnits = BigDecimal.ZERO;
            BigDecimal c = switch (s.method()) {
                case STRAIGHT_LINE -> {
                    int remaining = s.lifeMonths() == null ? 0 : s.lifeMonths() - charged;
                    yield remaining <= 1 ? left : round(left.divide(BigDecimal.valueOf(remaining), 10, RoundingMode.HALF_UP));
                }
                case REDUCING_BALANCE -> {
                    BigDecimal rate = s.annualRate() == null ? BigDecimal.ZERO : s.annualRate();
                    BigDecimal r = round(nbv.multiply(rate).divide(HUNDRED, 10, RoundingMode.HALF_UP).divide(TWELVE, 10, RoundingMode.HALF_UP));
                    // a life, when set, ends it at the residual
                    yield s.lifeMonths() != null && s.lifeMonths() - charged <= 1 ? left : r;
                }
                case UNITS_OF_PRODUCTION -> {
                    BigDecimal u = unitsIn == null ? null : unitsIn.apply(m);
                    BigDecimal unitsLeft = s.totalUnits() == null ? BigDecimal.ZERO : s.totalUnits().subtract(unitsUsed);
                    if (u == null || u.signum() <= 0 || unitsLeft.signum() <= 0) yield BigDecimal.ZERO;
                    monthUnits = u.min(unitsLeft);
                    yield monthUnits.compareTo(unitsLeft) >= 0 ? left
                            : round(left.multiply(monthUnits).divide(unitsLeft, 10, RoundingMode.HALF_UP));
                }
                case NONE, POOL -> BigDecimal.ZERO;
            };
            // a part of the month: the first under the daily convention, and the month of disposal
            if (convention == FinanceSettings.Convention.DAILY && s.method() != AssetBook.Method.UNITS_OF_PRODUCTION) {
                BigDecimal share = BigDecimal.ONE;
                if (m.equals(YearMonth.from(s.inService()))) {
                    share = BigDecimal.valueOf(m.lengthOfMonth() - s.inService().getDayOfMonth() + 1)
                            .divide(BigDecimal.valueOf(m.lengthOfMonth()), 10, RoundingMode.HALF_UP);
                }
                if (disposedOn != null && m.equals(YearMonth.from(disposedOn))) {
                    share = share.min(BigDecimal.valueOf(disposedOn.getDayOfMonth())
                            .divide(BigDecimal.valueOf(m.lengthOfMonth()), 10, RoundingMode.HALF_UP));
                }
                if (share.compareTo(BigDecimal.ONE) < 0 && c.compareTo(left) < 0) c = round(c.multiply(share));
            }
            if (c.compareTo(left) > 0) c = left;
            nbv = nbv.subtract(c);
            total = total.add(c);
            units = units.add(monthUnits);
            unitsUsed = unitsUsed.add(monthUnits);
            charged++;
            months++;
            to = m;
            if (nbv.subtract(residual).signum() <= 0) {
                fin = true;
                break;
            }
        }
        return new Charge(round(total), months, units, fin, nbv, charged, unitsUsed, to);
    }

    /**
     * Full year: the share of a posted line's charge that falls in the financial year starting {@code yearStart}, the
     * line covering {@code months} months up to {@code runMonth} (a catch-up may reach back before the year).
     */
    public static BigDecimal inYear(BigDecimal amount, int months, YearMonth runMonth, YearMonth yearStart) {
        if (amount == null || months <= 0 || runMonth.isBefore(yearStart)) return BigDecimal.ZERO;
        YearMonth from = runMonth.minusMonths(months - 1L);
        if (!from.isBefore(yearStart)) return amount;
        long inside = yearStart.until(runMonth, java.time.temporal.ChronoUnit.MONTHS) + 1;
        return round(amount.multiply(BigDecimal.valueOf(inside)).divide(BigDecimal.valueOf(months), 10, RoundingMode.HALF_UP));
    }

    /** To the pesewa. */
    public static BigDecimal round(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    /** The residual value from the category's residual %, rounded to the pesewa. */
    public static BigDecimal residual(BigDecimal cost, BigDecimal residualPercent) {
        if (cost == null || residualPercent == null || residualPercent.signum() <= 0) return BigDecimal.ZERO.setScale(2);
        return round(cost.multiply(residualPercent).divide(HUNDRED, 10, RoundingMode.HALF_UP));
    }

    /** The months of a book's financial year that a month falls in: the year it starts in (a July start: July 2026 is 2026/27 → 2026). */
    public static int financialYear(YearMonth m, int fyStartMonth) {
        return m.getMonthValue() >= fyStartMonth ? m.getYear() : m.getYear() - 1;
    }
}
