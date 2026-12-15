package com.pointregister.finance.application;

import com.pointregister.exception.ApiError;
import com.pointregister.finance.domain.GraClassRate;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

/**
 * Finance decisions that need no database: the yearly capital allowance of a pool, and how revaluations and
 * impairments move the books. The tax figures are what the platform calculates and presents; a Ghanaian tax adviser
 * confirms them, and the platform files nothing.
 */
public final class FinanceRules {
    private FinanceRules() {
    }

    // ---- public sector useful lives

    /**
     * The useful life a public-sector asset gets by its PFM class when neither the asset nor its category gives one
     * (MOH Financial Instructions 2024, straight line; the lower end where a range is given). Land: none (not
     * depreciated). Infrastructure: none given, so none here.
     */
    static final Map<String, Integer> PFM_LIVES = Map.of(
            "Buildings", 600,
            "Transport equipment", 60,
            "Plant and machinery", 36,
            "ICT equipment", 84,
            "Office equipment", 60,
            "Furniture and fittings", 84);

    /** The default life in months of a PFM class; null when there is none. */
    public static Integer pfmLifeMonths(String pfmClass) {
        return pfmClass == null ? null : PFM_LIVES.get(pfmClass.strip());
    }

    // ---- GRA capital allowances

    /**
     * A pool's year: opening written-down value + additions − disposal proceeds (+ repairs above the limit), the
     * allowance, a balancing charge, the closing value; the repairs deductible and those added to the pool, and why the
     * pool was allowed in full ({@code SMALL_POOL}, {@code POOL_EMPTIED}; null otherwise).
     */
    public record PoolYear(BigDecimal opening, BigDecimal additions, BigDecimal proceeds, BigDecimal allowance, BigDecimal balancingCharge,
                           BigDecimal closing, BigDecimal repairsDeductible, BigDecimal repairsAdded, String note) {
    }

    /**
     * What else the year needs (Act 896, Third Schedule; secondary sources, a tax adviser confirms): the days of the basis
     * period (the allowance is A × B × C ÷ 365), the repairs and improvements of the year with the % of the pool deductible
     * (the excess joins the pool), the amount below which a pool is allowed in full, and whether every asset of the
     * pool has left it by the year's end (what is left is then allowed). Limits null: not applied.
     */
    public record PoolExtras(int basisDays, BigDecimal repairs, BigDecimal repairsLimitPercent, BigDecimal smallPoolLimit, boolean poolEmptied) {
        public static final PoolExtras NONE = new PoolExtras(365, BigDecimal.ZERO, null, null, false);
    }

    /**
     * The year's computation. Reducing balance: the class rate on (opening + additions − proceeds). Straight line and
     * useful life: {@code straightLineAllowance} (worked out per asset: cost × rate, or cost ÷ life), never more than
     * what is left. Proceeds above what is in the pool are a balancing charge, for the adviser to review.
     */
    public static PoolYear poolYear(GraClassRate.Method method, BigDecimal ratePercent, BigDecimal opening, BigDecimal additions,
                                    BigDecimal proceeds, BigDecimal straightLineAllowance) {
        return poolYear(method, ratePercent, opening, additions, proceeds, straightLineAllowance, PoolExtras.NONE);
    }

    /** As above, with the basis period's days, the repairs, and the small and emptied pool (see {@link PoolExtras}). */
    public static PoolYear poolYear(GraClassRate.Method method, BigDecimal ratePercent, BigDecimal opening, BigDecimal additions,
                                    BigDecimal proceeds, BigDecimal straightLineAllowance, PoolExtras x) {
        BigDecimal o = nz(opening);
        BigDecimal a = nz(additions);
        BigDecimal p = nz(proceeds);
        BigDecimal base = o.add(a).subtract(p);
        // repairs: deductible up to the limit of the pool's value (none when the proceeds emptied it); the excess joins
        // the pool, so it first reduces a balancing charge before it adds to what is allowed
        BigDecimal repairs = nz(x.repairs());
        BigDecimal deductible = repairs;
        if (x.repairsLimitPercent() != null) {
            deductible = repairs.min(round(base.max(BigDecimal.ZERO).multiply(x.repairsLimitPercent())
                    .divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP)));
        }
        BigDecimal added = repairs.subtract(deductible);
        base = base.add(added);
        BigDecimal charge = BigDecimal.ZERO;
        if (base.signum() < 0) {
            charge = base.negate();
            base = BigDecimal.ZERO;
        }
        // the basis period: A × B × C ÷ 365
        BigDecimal days = BigDecimal.valueOf(x.basisDays()).divide(BigDecimal.valueOf(365), 10, RoundingMode.HALF_UP);
        BigDecimal allowance = switch (method) {
            case REDUCING_BALANCE -> round(base.multiply(nz(ratePercent)).divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP).multiply(days));
            case STRAIGHT_LINE, USEFUL_LIFE -> round(nz(straightLineAllowance).multiply(days)).min(base);
        };
        String note = null;
        if (method == GraClassRate.Method.REDUCING_BALANCE && base.signum() > 0) {
            if (x.poolEmptied()) {
                allowance = base;
                note = "POOL_EMPTIED";
            } else if (x.smallPoolLimit() != null && base.compareTo(x.smallPoolLimit()) < 0) {
                allowance = base;
                note = "SMALL_POOL";
            }
        }
        allowance = allowance.min(base);
        return new PoolYear(round(o), round(a), round(p), round(allowance), round(charge), round(base.subtract(allowance)), round(deductible),
                round(added), note);
    }

    /** 400 {@code BASIS_DAYS_INVALID}: a basis period is 1 to 731 days. */
    public static int basisDays(int days) {
        if (days < 1 || days > 731) throw new ApiError(HttpStatus.BAD_REQUEST, "A basis period is 1 to 731 days.", "BASIS_DAYS_INVALID");
        return days;
    }

    /**
     * The part of an addition to an older asset that joins the pool under the class 2 cost cap: only what fits under the
     * cap after the cost the asset had before the year ({@code costNow} less what was added since the year began).
     * {@code cap} null: all of it.
     */
    public static BigDecimal cappedAddition(BigDecimal costNow, BigDecimal addedSinceStart, BigDecimal addedInYear, BigDecimal cap) {
        BigDecimal added = nz(addedInYear);
        if (cap == null) return added;
        BigDecimal before = nz(costNow).subtract(nz(addedSinceStart));
        BigDecimal room = cap.subtract(before).max(BigDecimal.ZERO);
        return added.min(room);
    }

    /** 400 {@code PERCENT_INVALID}: a business-use share is more than 0 and at most 100. */
    public static BigDecimal businessUsePercent(BigDecimal p) {
        if (p.signum() <= 0 || p.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Business use is more than 0 % and at most 100 %.", "PERCENT_INVALID");
        }
        return p.setScale(2, RoundingMode.HALF_UP);
    }

    /** The part of a cost (or proceeds) that is the business's: the share of business use (100 % when not set). */
    public static BigDecimal businessShare(BigDecimal amount, BigDecimal businessUsePercent) {
        if (amount == null || businessUsePercent == null || businessUsePercent.compareTo(BigDecimal.valueOf(100)) >= 0) return amount;
        return round(amount.multiply(businessUsePercent).divide(BigDecimal.valueOf(100), 10, RoundingMode.HALF_UP));
    }

    // ---- revaluation and impairment

    /** How a revaluation moves the books: to the surplus, to the income statement, and what is left of each. */
    public record Revaluation(BigDecimal difference, BigDecimal toSurplus, BigDecimal toIncome, BigDecimal surplusAfter,
                              BigDecimal expensedAfter) {
    }

    /**
     * From carrying amount to the revalued amount. An increase first reverses decreases expensed before (as income), the
     * rest goes to the revaluation surplus; a decrease first uses up the surplus, the rest is expensed. {@code toIncome}
     * is positive for income, negative for an expense.
     */
    public static Revaluation revalue(BigDecimal carrying, BigDecimal revalued, BigDecimal surplus, BigDecimal expensed) {
        BigDecimal diff = round(revalued.subtract(carrying));
        BigDecimal s = nz(surplus);
        BigDecimal e = nz(expensed);
        if (diff.signum() >= 0) {
            BigDecimal reverse = diff.min(e);
            BigDecimal toSurplus = diff.subtract(reverse);
            return new Revaluation(diff, toSurplus, reverse, s.add(toSurplus), e.subtract(reverse));
        }
        BigDecimal decrease = diff.negate();
        BigDecimal fromSurplus = decrease.min(s);
        BigDecimal expense = decrease.subtract(fromSurplus);
        return new Revaluation(diff, fromSurplus.negate(), expense.negate(), s.subtract(fromSurplus), e.add(expense));
    }

    /**
     * 400 {@code IMPAIRMENT_INVALID} unless the recoverable amount is below the carrying amount (and not negative); the
     * loss.
     */
    public static BigDecimal impairmentLoss(BigDecimal carrying, BigDecimal recoverable) {
        if (recoverable == null || recoverable.signum() < 0 || recoverable.compareTo(carrying) >= 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "An impairment brings the carrying amount down to a lower recoverable amount.",
                    "IMPAIRMENT_INVALID");
        }
        return round(carrying.subtract(recoverable));
    }

    /**
     * The most an impairment reversal may add back: no more than the impairments recorded, and never above the carrying
     * amount the asset would have had without them ({@code unimpairedNbv}, depreciated all along on its full value: IAS
     * 36.117). 400 {@code REVERSAL_INVALID} above it.
     */
    public static BigDecimal reversal(BigDecimal amount, BigDecimal impairment, BigDecimal nbv, BigDecimal unimpairedNbv) {
        BigDecimal cap = nz(impairment).min(nz(unimpairedNbv).subtract(nz(nbv)).max(BigDecimal.ZERO));
        if (amount == null || amount.signum() <= 0 || amount.compareTo(cap) > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A reversal is above 0 and at most " + round(cap).toPlainString()
                    + " (the impairment, up to the value without it).", "REVERSAL_INVALID");
        }
        return round(amount);
    }

    /** 400 {@code AMOUNT_INVALID} for a negative amount or more than 2 decimals; null stays null. */
    public static BigDecimal money(BigDecimal value) {
        if (value == null) return null;
        if (value.signum() < 0 || value.stripTrailingZeros().scale() > 2 || value.precision() - value.scale() > 14) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Enter an amount of 0 or more, with at most 2 decimals.", "AMOUNT_INVALID");
        }
        return value;
    }

    static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    static BigDecimal round(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }
}
