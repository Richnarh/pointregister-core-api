package com.pointregister.construction.application;

import com.pointregister.construction.domain.PlantHire;
import com.pointregister.construction.domain.Project;
import com.pointregister.construction.domain.StatutoryInspection;
import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

/** The Construction pack's rules: hire states and costs, allocation days, plant log hours, statutory due dates. No Spring, no database. */
public final class ConRules {
    /** An on-hire machine is DUE_OFF this many days before its expected off-hire day. */
    public static final int OFF_HIRE_WARNING_DAYS = 3;
    /** The most logs sent in one go (a site's daily sheet). */
    public static final int MAX_LOGS = 200;

    /** ON_HIRE; DUE_OFF: its expected off-hire day is within the warning; OVERDUE: past it and still on hire; OFF_HIRED. */
    public enum HireState { ON_HIRE, DUE_OFF, OVERDUE, OFF_HIRED }

    /** The latest examination of a kind: VALID; DUE_SOON: the next is due within the warning; OVERDUE; FAILED. */
    public enum StatutoryState { VALID, DUE_SOON, OVERDUE, FAILED }

    private ConRules() {
    }

    public static String hireNumber(int year, long n) {
        return String.format("HIR-%d-%05d", year, n);
    }

    public static HireState hireState(PlantHire.Status status, LocalDate expectedOff, LocalDate today) {
        if (status == PlantHire.Status.OFF_HIRED) return HireState.OFF_HIRED;
        if (expectedOff == null) return HireState.ON_HIRE;
        if (expectedOff.isBefore(today)) return HireState.OVERDUE;
        return expectedOff.isAfter(today.plusDays(OFF_HIRE_WARNING_DAYS)) ? HireState.ON_HIRE : HireState.DUE_OFF;
    }

    /** Days of a rate unit, for pro-rata costs: a week's rate is 7 days', a month's 30 days'. */
    public static int unitDays(PlantHire.RateUnit unit) {
        return switch (unit) {
            case DAY -> 1;
            case WEEK -> 7;
            case MONTH -> 30;
        };
    }

    /**
     * The days of {@code start..end} (end null: still running, up to {@code today}) that fall in {@code from..to}
     * (either null: open), both ends counted; 0 when they do not meet.
     */
    public static long daysIn(LocalDate start, LocalDate end, LocalDate today, LocalDate from, LocalDate to) {
        LocalDate last = end != null ? end : today;
        LocalDate a = from != null && from.isAfter(start) ? from : start;
        LocalDate b = to != null && to.isBefore(last) ? to : last;
        return b.isBefore(a) ? 0 : ChronoUnit.DAYS.between(a, b) + 1;
    }

    /**
     * The days an allocation is charged in {@code from..to}: from the day allocated to the day before it was released
     * (the release day belongs to the next project when plant is transferred; released the day it came: that one day),
     * still open: to today.
     */
    public static long allocationDays(LocalDate allocated, LocalDate released, LocalDate today, LocalDate from, LocalDate to) {
        LocalDate last = released == null ? today : released.equals(allocated) ? released : released.minusDays(1);
        return daysIn(allocated, last, today, from, to);
    }

    /** A hire's cost for {@code days}: pro rata by day of its rate unit, to the cent. */
    public static BigDecimal hireCost(BigDecimal rate, PlantHire.RateUnit unit, long days) {
        return rate.multiply(BigDecimal.valueOf(days)).divide(BigDecimal.valueOf(unitDays(unit)), 2, RoundingMode.HALF_UP);
    }

    /** An allocation's cost for {@code days} at its rate a day; null when it has no rate. */
    public static BigDecimal allocationCost(BigDecimal ratePerDay, long days) {
        return ratePerDay == null ? null : ratePerDay.multiply(BigDecimal.valueOf(days)).setScale(2, RoundingMode.HALF_UP);
    }

    /** Hours of a log: 0 to 24 in tenths (null: 0). 400 {@code HOURS_INVALID}. */
    public static BigDecimal hours(BigDecimal value) {
        if (value == null) return BigDecimal.ZERO.setScale(1);
        if (value.signum() < 0 || value.compareTo(BigDecimal.valueOf(24)) > 0 || value.stripTrailingZeros().scale() > 1) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Hours are 0 to 24, in tenths.", "HOURS_INVALID");
        }
        return value.setScale(1, RoundingMode.UNNECESSARY);
    }

    /** A day's hours together: above 0 and no more than 24. 400 {@code HOURS_INVALID}. */
    public static void dayHours(BigDecimal worked, BigDecimal idle, BigDecimal down) {
        BigDecimal total = worked.add(idle).add(down);
        if (total.signum() == 0) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the hours worked, idle or broken down.", "HOURS_INVALID");
        if (total.compareTo(BigDecimal.valueOf(24)) > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A day has no more than 24 hours.", "HOURS_INVALID");
        }
    }

    /** {@code part} as a percentage of {@code whole}, to one decimal; null when the whole is 0. */
    public static BigDecimal percent(BigDecimal part, BigDecimal whole) {
        if (whole == null || whole.signum() == 0) return null;
        return part.multiply(BigDecimal.valueOf(100)).divide(whole, 1, RoundingMode.HALF_UP);
    }

    /**
     * The next examination's day: the one given, else the kind's usual interval (thorough examination and pressure
     * test 12 months, scaffold inspection 7 days, electrical test 3 months). 400 {@code NEXT_DUE_REQUIRED} for OTHER
     * without one, {@code DATE_INVALID} before the day inspected.
     */
    public static LocalDate nextDue(StatutoryInspection.Kind kind, LocalDate inspectedOn, LocalDate given) {
        LocalDate due = given != null ? given : switch (kind) {
            case THOROUGH_EXAMINATION, PRESSURE_TEST -> inspectedOn.plusMonths(12);
            case SCAFFOLD_INSPECTION -> inspectedOn.plusDays(7);
            case ELECTRICAL_TEST -> inspectedOn.plusMonths(3);
            case OTHER -> null;
        };
        if (due == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the day the next one is due.", "NEXT_DUE_REQUIRED");
        if (due.isBefore(inspectedOn)) throw new ApiError(HttpStatus.BAD_REQUEST, "The next one cannot be due before this one.", "DATE_INVALID");
        return due;
    }

    /** Days before the next is due that it shows DUE_SOON: 2 for a weekly scaffold inspection, 30 otherwise. */
    public static int dueSoonDays(StatutoryInspection.Kind kind) {
        return kind == StatutoryInspection.Kind.SCAFFOLD_INSPECTION ? 2 : 30;
    }

    public static StatutoryState statutoryState(StatutoryInspection.Kind kind, StatutoryInspection.Result result, LocalDate nextDue, LocalDate today) {
        if (result == StatutoryInspection.Result.FAIL) return StatutoryState.FAILED;
        if (nextDue.isBefore(today)) return StatutoryState.OVERDUE;
        return nextDue.isAfter(today.plusDays(dueSoonDays(kind))) ? StatutoryState.VALID : StatutoryState.DUE_SOON;
    }

    /** Whether an asset whose latest examination stands so may be put to work: not failed, not overdue. */
    public static boolean fitForUse(StatutoryState state) {
        return state != StatutoryState.FAILED && state != StatutoryState.OVERDUE;
    }

    /** A project still taking plant: not completed or cancelled. */
    public static boolean open(Project.Status status) {
        return status != Project.Status.COMPLETED && status != Project.Status.CANCELLED;
    }

    /**
     * A status a project is changed to by hand (PATCH): PLANNED, ACTIVE or ON_HOLD, from an open project. Closing is its
     * own step. 400 {@code STATUS_INVALID}.
     */
    public static Project.Status status(Project.Status to) {
        if (to != null && !open(to)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Complete or cancel a project with its own step.", "STATUS_INVALID");
        }
        return to;
    }

    /** A code tidied: upper case, spaces collapsed, at most 30. 400 {@code CODE_REQUIRED}, {@code TEXT_TOO_LONG}. */
    public static String code(String value) {
        String v = value == null ? null : value.strip().replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
        if (v == null || v.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the project's code.", "CODE_REQUIRED");
        if (v.length() > 30) throw new ApiError(HttpStatus.BAD_REQUEST, "The code is at most 30 characters.", "TEXT_TOO_LONG");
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

    /** An amount of 0 or more with at most 2 decimals; null when not given. 400 {@code AMOUNT_INVALID}. */
    public static BigDecimal amount(BigDecimal value) {
        if (value == null) return null;
        if (value.signum() < 0 || value.stripTrailingZeros().scale() > 2 || value.compareTo(new BigDecimal("1000000000000")) >= 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The amount is 0 or more, with at most 2 decimals.", "AMOUNT_INVALID");
        }
        return value.setScale(2, RoundingMode.HALF_UP);
    }

    /** A reading or litres: 0 or more with at most one decimal; null when not given. 400 {@code READING_INVALID}. */
    public static BigDecimal reading(BigDecimal value, BigDecimal max) {
        if (value == null) return null;
        if (value.signum() < 0 || value.stripTrailingZeros().scale() > 1 || value.compareTo(max) >= 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A reading is 0 or more, with at most one decimal.", "READING_INVALID");
        }
        return value.setScale(1, RoundingMode.UNNECESSARY);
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

    /** {@code day} not before {@code first}; 400 {@code DATE_INVALID}. */
    public static LocalDate notBefore(LocalDate day, LocalDate first, String message) {
        if (day != null && first != null && day.isBefore(first)) throw new ApiError(HttpStatus.BAD_REQUEST, message, "DATE_INVALID");
        return day;
    }

    /** A period {@code from..to}: {@code to} not before {@code from}. 400 {@code PERIOD_INVALID}. */
    public static void period(LocalDate from, LocalDate to) {
        if (from != null && to != null && to.isBefore(from)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The period ends before it starts.", "PERIOD_INVALID");
        }
    }
}
