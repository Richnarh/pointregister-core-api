package com.pointregister.education.application;

import com.pointregister.education.domain.PupilLoan;
import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** The Education pack's rules: numbers, terms, due dates, copies of a set, returns and values. No Spring, no database. */
public final class EduRules {
    /** The most items lent in one go, and copies of a set to one pupil. */
    public static final int MAX_ITEMS = 50;
    public static final int MAX_COPIES = 50;
    /** The most pupils of a class a set is lent to in one go. */
    public static final int MAX_CLASS = 200;

    /** Where a term stands today. */
    public enum TermState { UPCOMING, CURRENT, ENDED }

    private EduRules() {
    }

    public static String loanNumber(int year, long n) {
        return String.format("PLN-%d-%05d", year, n);
    }

    public static TermState termState(LocalDate startsOn, LocalDate endsOn, LocalDate today) {
        if (today.isBefore(startsOn)) return TermState.UPCOMING;
        return today.isAfter(endsOn) ? TermState.ENDED : TermState.CURRENT;
    }

    /**
     * When a loan is due back: the date given, else the term's return day; 400 {@code DUE_DATE_REQUIRED} with neither,
     * {@code DUE_BEFORE_LENT} before the day it is lent.
     */
    public static LocalDate dueOn(LocalDate given, LocalDate termReturnsDueOn, LocalDate lentOn) {
        LocalDate due = given != null ? given : termReturnsDueOn;
        if (due == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the term, or the day it is due back.", "DUE_DATE_REQUIRED");
        if (due.isBefore(lentOn)) throw new ApiError(HttpStatus.BAD_REQUEST, "It cannot be due back before it is lent.", "DUE_BEFORE_LENT");
        return due;
    }

    /** Days past the due day (0 when not late), counted to the day it came back or today. */
    public static int daysLate(LocalDate dueOn, LocalDate backOn, LocalDate today) {
        LocalDate until = backOn != null ? backOn : today;
        return until.isAfter(dueOn) ? (int) ChronoUnit.DAYS.between(dueOn, until) : 0;
    }

    /**
     * The copies of a set still on the shelf: its copies less those out; {@code null} for an asset that is not a set
     * (no number of copies, lent one at a time).
     */
    public static Integer copiesLeft(Integer copies, int out) {
        return copies == null ? null : Math.max(0, copies - out);
    }

    /** The number of copies of a set, read from its volumes field (a whole number of 1 or more), else null. */
    public static Integer copies(String volumes) {
        if (volumes == null || volumes.isBlank()) return null;
        try {
            BigDecimal v = new BigDecimal(volumes.strip());
            if (v.signum() <= 0 || v.stripTrailingZeros().scale() > 0) return null;
            return v.intValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
    }

    /**
     * How many to lend: one of an asset that is not a set; 1 to {@link #MAX_COPIES} copies of a set, no more than are
     * left. 400 {@code QUANTITY_INVALID}; 409 {@code NOT_ENOUGH_COPIES}.
     */
    public static int quantity(Integer asked, Integer copiesLeft, String label) {
        int q = asked == null ? 1 : asked;
        if (copiesLeft == null) {
            if (q != 1) throw new ApiError(HttpStatus.BAD_REQUEST, label + " is lent one at a time.", "QUANTITY_INVALID");
            return 1;
        }
        if (q < 1 || q > MAX_COPIES) throw new ApiError(HttpStatus.BAD_REQUEST, "Lend 1 to " + MAX_COPIES + " copies.", "QUANTITY_INVALID");
        if (q > copiesLeft) {
            throw new ApiError(HttpStatus.CONFLICT, label + " has " + copiesLeft + (copiesLeft == 1 ? " copy" : " copies") + " left.", "NOT_ENOUGH_COPIES");
        }
        return q;
    }

    /**
     * A return: how many came back (all by default), 0 to the quantity lent. RETURNED when any came back, LOST when none.
     * 400 {@code QUANTITY_INVALID}.
     */
    public static int returned(Integer back, int lent) {
        int b = back == null ? lent : back;
        if (b < 0 || b > lent) throw new ApiError(HttpStatus.BAD_REQUEST, "Between 0 and " + lent + " came back.", "QUANTITY_INVALID");
        return b;
    }

    public static PupilLoan.Status statusAfterReturn(int back) {
        return back == 0 ? PupilLoan.Status.LOST : PupilLoan.Status.RETURNED;
    }

    /** A class name tidied: spaces collapsed, at most 40 characters. 400 {@code CLASS_REQUIRED}, {@code TEXT_TOO_LONG}. */
    public static String className(String value) {
        String v = value == null ? null : value.strip().replaceAll("\\s+", " ");
        if (v == null || v.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the pupil's class.", "CLASS_REQUIRED");
        if (v.length() > 40) throw new ApiError(HttpStatus.BAD_REQUEST, "The class is at most 40 characters.", "TEXT_TOO_LONG");
        return v;
    }

    /** Text tidied; null when blank. 400 {@code TEXT_TOO_LONG}. */
    public static String text(String value, int max) {
        if (value == null || value.isBlank()) return null;
        String v = value.strip();
        if (v.length() > max) throw new ApiError(HttpStatus.BAD_REQUEST, "A text is longer than " + max + " characters.", "TEXT_TOO_LONG");
        return v;
    }

    public static String required(String value, int max, String message, String code) {
        String v = text(value, max);
        if (v == null) throw new ApiError(HttpStatus.BAD_REQUEST, message, code);
        return v;
    }

    /** An amount above 0 with at most 2 decimals; null when not given. 400 {@code AMOUNT_INVALID}. */
    public static BigDecimal amount(BigDecimal value) {
        if (value == null) return null;
        if (value.signum() <= 0 || value.stripTrailingZeros().scale() > 2 || value.compareTo(new BigDecimal("1000000000")) >= 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The amount is above 0, with at most 2 decimals.", "AMOUNT_INVALID");
        }
        return value.setScale(2, RoundingMode.UNNECESSARY);
    }

    /** A currency code like GHS; 400 {@code CURRENCY_INVALID}. */
    public static String currency(String value) {
        String c = value == null ? null : value.strip().toUpperCase(Locale.ROOT);
        if (c == null || !c.matches("^[A-Z]{3}$")) throw new ApiError(HttpStatus.BAD_REQUEST, "The currency is a code like GHS.", "CURRENCY_INVALID");
        return c;
    }

    /** Not after today; 400 {@code DATE_IN_FUTURE}. */
    public static LocalDate notFuture(LocalDate day, LocalDate today, String what) {
        if (day.isAfter(today)) throw new ApiError(HttpStatus.BAD_REQUEST, what + " cannot be in the future.", "DATE_IN_FUTURE");
        return day;
    }

    /** A term's dates: it ends on or after it starts; the return day is on or after the start (the end by default). */
    public static LocalDate[] termDates(LocalDate startsOn, LocalDate endsOn, LocalDate returnsDueOn) {
        if (startsOn == null || endsOn == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the term's first and last days.", "DATES_REQUIRED");
        if (endsOn.isBefore(startsOn)) throw new ApiError(HttpStatus.BAD_REQUEST, "The term ends before it starts.", "PERIOD_INVALID");
        LocalDate due = returnsDueOn == null ? endsOn : returnsDueOn;
        if (due.isBefore(startsOn)) throw new ApiError(HttpStatus.BAD_REQUEST, "Things cannot be due back before the term starts.", "PERIOD_INVALID");
        return new LocalDate[]{startsOn, endsOn, due};
    }

    /** The items asked for, without blanks or repeats of an asset; 1 to {@link #MAX_ITEMS}. 400 {@code ITEMS_REQUIRED}, {@code TOO_MANY_ITEMS}. */
    public static <T> List<T> items(List<T> in, java.util.function.Function<T, UUID> asset) {
        List<T> out = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        if (in != null) for (T t : in) if (t != null && asset.apply(t) != null && seen.add(asset.apply(t))) out.add(t);
        if (out.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose what is lent.", "ITEMS_REQUIRED");
        if (out.size() > MAX_ITEMS) throw new ApiError(HttpStatus.BAD_REQUEST, "Lend at most " + MAX_ITEMS + " items at once.", "TOO_MANY_ITEMS");
        return out;
    }
}
