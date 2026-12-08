package com.pointregister.retail.application;

import com.pointregister.exception.ApiError;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** The Retail pack's rules: when an outlet is due an audit, when an asset sells too little, why it may be recovered. */
public final class RetailRules {
    /** Months in a row below the minimum before an asset is a candidate for recovery. */
    public static final int MONTHS_BELOW = 3;

    /** What an outlet needs attention for. */
    public enum OutletFlag { AUDIT_DUE, NOT_FOUND, BELOW_MINIMUM, RECOVERY_OPEN, NO_EQUIPMENT }

    /** Why a placed asset may be brought back. */
    public enum RecoveryReason { NOT_FOUND, BELOW_MINIMUM, NO_SALES }

    private RetailRules() {
    }

    /** The month a day falls in, as its first day. */
    public static LocalDate month(LocalDate day) {
        return day == null ? null : day.withDayOfMonth(1);
    }

    /** The last full month before {@code today}'s. */
    public static LocalDate lastMonth(LocalDate today) {
        return month(today).minusMonths(1);
    }

    /**
     * When the outlet's equipment is next audited: {@code auditDays} after its last audit, or after its first
     * placement when it has never been audited; null with nothing placed.
     */
    public static LocalDate auditDue(LocalDate lastAudit, LocalDate firstPlaced, int auditDays) {
        LocalDate from = lastAudit != null ? lastAudit : firstPlaced;
        return from == null ? null : from.plusDays(auditDays);
    }

    /** Days past the due day; 0 when not yet due or nothing is due. */
    public static int daysOverdue(LocalDate due, LocalDate today) {
        return due == null || !due.isBefore(today) ? 0 : (int) ChronoUnit.DAYS.between(due, today);
    }

    /** Whether a month's cases fall short of the minimum (no figure or no minimum: no). */
    public static boolean below(Integer cases, Integer minimum) {
        return cases != null && minimum != null && minimum > 0 && cases < minimum;
    }

    /**
     * The months in a row, from the newest back, whose figure is below the minimum. {@code newestFirst} holds one
     * figure a month (null: none recorded, which ends the run).
     */
    public static int monthsBelow(List<Integer> newestFirst, Integer minimum) {
        int n = 0;
        for (Integer cases : newestFirst) {
            if (!below(cases, minimum)) break;
            n++;
        }
        return n;
    }

    /** Whether the last {@link #MONTHS_BELOW} months are all recorded and all nothing sold. */
    public static boolean noSales(List<Integer> newestFirst) {
        if (newestFirst.size() < MONTHS_BELOW) return false;
        for (int i = 0; i < MONTHS_BELOW; i++) {
            Integer cases = newestFirst.get(i);
            if (cases == null || cases != 0) return false;
        }
        return true;
    }

    /** Why a placed asset may be recovered: missing at its last audit, short of its minimum, or nothing sold. */
    public static Set<RecoveryReason> reasons(Boolean lastFound, List<Integer> newestFirst, Integer minimum) {
        Set<RecoveryReason> out = EnumSet.noneOf(RecoveryReason.class);
        if (Boolean.FALSE.equals(lastFound)) out.add(RecoveryReason.NOT_FOUND);
        if (monthsBelow(newestFirst, minimum) >= MONTHS_BELOW) out.add(RecoveryReason.BELOW_MINIMUM);
        if (noSales(newestFirst)) out.add(RecoveryReason.NO_SALES);
        return out;
    }

    /** An outlet's flags from its counts. */
    public static Set<OutletFlag> flags(int equipment, LocalDate auditDue, LocalDate today, int notFound, int belowMinimum, int recoveryOpen) {
        Set<OutletFlag> out = EnumSet.noneOf(OutletFlag.class);
        if (equipment == 0) {
            out.add(OutletFlag.NO_EQUIPMENT);
            return out;
        }
        if (auditDue != null && !auditDue.isAfter(today)) out.add(OutletFlag.AUDIT_DUE);
        if (notFound > 0) out.add(OutletFlag.NOT_FOUND);
        if (belowMinimum > 0) out.add(OutletFlag.BELOW_MINIMUM);
        if (recoveryOpen > 0) out.add(OutletFlag.RECOVERY_OPEN);
        return out;
    }

    /** {@code part} of {@code whole} in percent, one decimal; null of nothing. */
    public static BigDecimal percent(long part, long whole) {
        if (whole <= 0) return null;
        return BigDecimal.valueOf(part * 100L).divide(BigDecimal.valueOf(whole), 1, RoundingMode.HALF_UP);
    }

    public static int auditDays(int days) {
        if (days < 7 || days > 365) throw new ApiError(HttpStatus.BAD_REQUEST, "Audited every 7 to 365 days.", "DAYS_INVALID");
        return days;
    }

    public static int cases(Integer cases) {
        if (cases == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the cases sold.", "CASES_REQUIRED");
        if (cases < 0 || cases > 1_000_000) throw new ApiError(HttpStatus.BAD_REQUEST, "Between 0 and 1,000,000 cases.", "CASES_INVALID");
        return cases;
    }

    /** A whole number from an attribute's text; null when absent or not a number. */
    public static Integer integer(String v) {
        if (v == null || v.isBlank()) return null;
        try {
            return new BigDecimal(v.strip()).intValue();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Trimmed text of at most {@code max} characters; blank is null. */
    public static String text(String s, int max) {
        String t = JavaUtils.trimToNull(s);
        if (t != null && t.length() > max) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + max + " characters.", "TEXT_TOO_LONG");
        return t;
    }
}
