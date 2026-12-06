package com.pointregister.religious.application;

import com.pointregister.exception.ApiError;
import com.pointregister.religious.domain.Resolution;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Locale;

/** The Religious pack's rules: hire charges, numbers, the trustees' quorum and outcome. No Spring, no database. */
public final class ReligiousRules {

    private ReligiousRules() {
    }

    /** Days of a hire: every started 24 hours counts as a day, one at least (as a booking counts them). */
    public static int days(OffsetDateTime from, OffsetDateTime to) {
        if (from == null || to == null || !to.isAfter(from)) return 1;
        long minutes = Duration.between(from, to).toMinutes();
        return (int) Math.max(1, (minutes + 24 * 60 - 1) / (24 * 60));
    }

    /** A hire's charge: the day rate times the quantity times the days, to two decimals; zero without a rate. */
    public static BigDecimal charge(BigDecimal ratePerDay, int quantity, int days) {
        if (ratePerDay == null || ratePerDay.signum() <= 0) return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        return ratePerDay.multiply(BigDecimal.valueOf((long) Math.max(1, quantity) * Math.max(1, days))).setScale(2, RoundingMode.HALF_UP);
    }

    /** THX-2026-00001, RCT-..., POST-..., TR-... */
    public static String number(String prefix, int year, long n) {
        return prefix + "-" + year + "-" + String.format(Locale.ROOT, "%05d", n);
    }

    /** The trustees needed to carry a resolution: a simple majority of those serving. */
    public static int quorum(int trustees) {
        return Math.max(1, trustees / 2 + 1);
    }

    /**
     * Where a resolution stands after a vote: APPROVED once the approving votes reach the quorum; REJECTED once enough
     * have voted against that the quorum can no longer be reached; PENDING otherwise.
     */
    public static Resolution.Status outcome(int approve, int reject, int trustees, int quorum) {
        if (approve >= quorum) return Resolution.Status.APPROVED;
        if (trustees - reject < quorum) return Resolution.Status.REJECTED;
        return Resolution.Status.PENDING;
    }

    /** A payment against what is due: more than zero, and not past the balance (400 {@code AMOUNT_INVALID}, 409 {@code OVERPAYMENT}). */
    public static BigDecimal payment(BigDecimal amount, BigDecimal balance) {
        if (amount == null || amount.signum() <= 0) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the amount paid.", "AMOUNT_INVALID");
        BigDecimal a = amount.setScale(2, RoundingMode.HALF_UP);
        if (balance != null && a.compareTo(balance) > 0) {
            throw new ApiError(HttpStatus.CONFLICT, "That is more than the balance of " + balance.toPlainString() + ".", "OVERPAYMENT");
        }
        return a;
    }

    public static String text(String value, int max, String code) {
        if (value == null || value.isBlank()) return null;
        String v = value.strip();
        if (v.length() > max) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + max + " characters.", code);
        return v;
    }

    public static String required(String value, int max, String code, String message) {
        String v = text(value, max, "TEXT_TOO_LONG");
        if (v == null) throw new ApiError(HttpStatus.BAD_REQUEST, message, code);
        return v;
    }

    public static Integer integer(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return new BigDecimal(value.strip()).intValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
    }

    public static BigDecimal decimal(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return new BigDecimal(value.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
