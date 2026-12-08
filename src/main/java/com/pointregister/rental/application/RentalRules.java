package com.pointregister.rental.application;

import com.pointregister.exception.ApiError;
import com.pointregister.rental.domain.RentalCharge;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The Rental pack's rules: a return's counts, how late it is, what a charge comes to, where a charge may go next. */
public final class RentalRules {
    /** A return within this long after the booking's end is on time. */
    public static final Duration GRACE = Duration.ofHours(2);

    private static final Map<RentalCharge.Status, Set<RentalCharge.Status>> NEXT = Map.of(
            RentalCharge.Status.OPEN, Set.of(RentalCharge.Status.INVOICED, RentalCharge.Status.DEDUCTED, RentalCharge.Status.WAIVED),
            RentalCharge.Status.INVOICED, Set.of(RentalCharge.Status.PAID, RentalCharge.Status.WAIVED));

    private RentalRules() {
    }

    /** A return's or a charge's number: RI-2026-00001, RC-2026-00001. */
    public static String number(String prefix, int year, long seq) {
        return prefix + "-" + year + "-" + String.format(Locale.ROOT, "%05d", seq);
    }

    /** Whole days late (any part of a day counts), after the grace; 0 when back in time. */
    public static int daysLate(OffsetDateTime endsAt, OffsetDateTime returnedAt) {
        if (endsAt == null || returnedAt == null || !returnedAt.isAfter(endsAt.plus(GRACE))) return 0;
        long hours = Duration.between(endsAt, returnedAt).toHours();
        return (int) Math.max(1, (hours + 23) / 24);
    }

    /**
     * A line's counts, checked: back and missing make up what went out, damaged pieces are among those back. 400
     * {@code COUNT_INVALID}.
     */
    public static void counts(int out, int returned, int damaged, int missing) {
        if (returned < 0 || damaged < 0 || missing < 0 || returned + missing != out || damaged > returned) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Back and missing make up the " + out + " that went out; damaged ones are among those back.",
                    "COUNT_INVALID");
        }
    }

    /** The default charge for a damaged piece: half of what replacing it costs. */
    public static BigDecimal damagedEach(BigDecimal replacementCost) {
        return replacementCost == null ? null : replacementCost.divide(BigDecimal.valueOf(2), 2, RoundingMode.HALF_UP);
    }

    /** The unit amount times the quantity, to two decimals; 400 {@code AMOUNT_INVALID} past what a charge holds. */
    public static BigDecimal charge(BigDecimal unit, int quantity) {
        BigDecimal amount = unit.multiply(BigDecimal.valueOf(quantity)).setScale(2, RoundingMode.HALF_UP);
        if (amount.compareTo(new BigDecimal("1000000000000")) >= 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "That charge is too large.", "AMOUNT_INVALID");
        }
        return amount;
    }

    /** 409 {@code STATUS_INVALID} unless a charge may go from one status to the other. */
    public static void requireStep(RentalCharge.Status from, RentalCharge.Status to) {
        if (!NEXT.getOrDefault(from, Set.of()).contains(to)) {
            throw new ApiError(HttpStatus.CONFLICT, "A " + from.name().toLowerCase(Locale.ROOT) + " charge cannot become "
                    + to.name().toLowerCase(Locale.ROOT) + ".", "STATUS_INVALID");
        }
    }

    /** The days of [start, end] that fall in [from, to], both ends counted; 0 when apart. */
    public static int overlapDays(LocalDate start, LocalDate end, LocalDate from, LocalDate to) {
        LocalDate a = start.isAfter(from) ? start : from;
        LocalDate b = end.isBefore(to) ? end : to;
        return b.isBefore(a) ? 0 : (int) ChronoUnit.DAYS.between(a, b) + 1;
    }

    /** {@code part} of {@code whole} in percent, one decimal, at most 100; null of nothing. */
    public static BigDecimal percent(long part, long whole) {
        if (whole <= 0) return null;
        return BigDecimal.valueOf(Math.min(part, whole) * 100L).divide(BigDecimal.valueOf(whole), 1, RoundingMode.HALF_UP);
    }

    /** An amount of money: 0 or more, below a billion, at most two decimals. 400 {@code AMOUNT_INVALID}. */
    public static BigDecimal money(BigDecimal v) {
        if (v == null) return null;
        if (v.signum() < 0 || v.compareTo(new BigDecimal("1000000000")) >= 0 || v.stripTrailingZeros().scale() > 2) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Amounts are 0 or more, with at most 2 decimals.", "AMOUNT_INVALID");
        }
        return v.setScale(2, RoundingMode.UNNECESSARY);
    }

    /** A number from an attribute's text; null when absent or not a number. */
    public static BigDecimal decimal(String v) {
        if (v == null || v.isBlank()) return null;
        try {
            return new BigDecimal(v.strip());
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
