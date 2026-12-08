package com.pointregister.energy.application;

import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.Locale;

/**
 * The Energy pack's rules: the state of a certificate and the template field it keeps up to date, when an HSE round is
 * next due, the state of a corrective action and its default time to fix. No Spring, no database.
 */
public final class EnergyRules {
    /** A certificate expiring within this many days is EXPIRING. */
    public static final int CERTIFICATE_WARNING_DAYS = 60;
    /** A round due within this many days (or its interval, if shorter) is DUE. */
    public static final int ROUND_WARNING_DAYS = 7;

    public enum Kind { NPA_LICENCE, EPA_PERMIT, PRESSURE_TEST, CALIBRATION, FIRE_CERTIFICATE, INSURANCE, OTHER }

    public enum CertificateState { VALID, EXPIRING, EXPIRED, NO_EXPIRY, REPLACED }

    /** PAUSED: not active; DUE: due within the warning; OVERDUE: past its due date. */
    public enum RoundState { OK, DUE, OVERDUE, PAUSED }

    public enum Severity { LOW, MEDIUM, HIGH, CRITICAL }

    public enum ActionState { OPEN, OVERDUE, DONE, CANCELLED }

    private EnergyRules() {
    }

    // ---- certificates

    public static CertificateState certificateState(LocalDate expiresOn, boolean replaced, LocalDate today) {
        if (replaced) return CertificateState.REPLACED;
        if (expiresOn == null) return CertificateState.NO_EXPIRY;
        if (expiresOn.isBefore(today)) return CertificateState.EXPIRED;
        if (!expiresOn.isAfter(today.plusDays(CERTIFICATE_WARNING_DAYS))) return CertificateState.EXPIRING;
        return CertificateState.VALID;
    }

    /** The template's tracked date a certificate of this kind keeps (its reminders follow it), or null. */
    public static String dateField(Kind kind) {
        return switch (kind) {
            case NPA_LICENCE -> "npa_licence_expiry";
            case EPA_PERMIT -> "epa_permit_expiry";
            case PRESSURE_TEST -> "pressure_test_due";
            case CALIBRATION -> "calibration_due";
            case FIRE_CERTIFICATE -> "fire_certificate_expiry";
            case INSURANCE -> "insurance_expiry";
            case OTHER -> null;
        };
    }

    /** The template's field for a certificate's number, or null. */
    public static String numberField(Kind kind) {
        return kind == Kind.NPA_LICENCE ? "npa_licence_number" : null;
    }

    /** A plain name of the kind, for messages and lists. */
    public static String label(Kind kind) {
        return switch (kind) {
            case NPA_LICENCE -> "NPA licence";
            case EPA_PERMIT -> "EPA permit";
            case PRESSURE_TEST -> "Pressure test";
            case CALIBRATION -> "GSA calibration";
            case FIRE_CERTIFICATE -> "Fire certificate";
            case INSURANCE -> "Insurance";
            case OTHER -> "Other";
        };
    }

    // ---- HSE rounds

    /** The next due date: its start until it has been done, then the last completion plus the interval. */
    public static LocalDate nextDue(LocalDate startsOn, int everyDays, LocalDate lastDone) {
        if (lastDone == null || lastDone.isBefore(startsOn)) return startsOn;
        return lastDone.plusDays(everyDays);
    }

    public static RoundState roundState(boolean active, LocalDate due, int everyDays, LocalDate today) {
        if (!active) return RoundState.PAUSED;
        if (due.isBefore(today)) return RoundState.OVERDUE;
        if (!due.isAfter(today.plusDays(Math.min(ROUND_WARNING_DAYS, everyDays)))) return RoundState.DUE;
        return RoundState.OK;
    }

    // ---- corrective actions

    public static ActionState actionState(String status, LocalDate dueOn, LocalDate today) {
        if ("DONE".equals(status)) return ActionState.DONE;
        if ("CANCELLED".equals(status)) return ActionState.CANCELLED;
        return dueOn != null && dueOn.isBefore(today) ? ActionState.OVERDUE : ActionState.OPEN;
    }

    /** Days to put right an action of this severity, when no date is given. */
    public static int daysToFix(Severity severity) {
        return switch (severity) {
            case CRITICAL -> 1;
            case HIGH -> 7;
            case MEDIUM -> 30;
            case LOW -> 90;
        };
    }

    public static String actionNumber(int year, long n) {
        return String.format(Locale.ROOT, "HSE-%d-%05d", year, n);
    }

    /** Passed out of completed, as a percentage with one decimal; null when none was completed. */
    public static BigDecimal passRate(int passed, int completed) {
        if (completed <= 0) return null;
        return BigDecimal.valueOf(passed * 100.0 / completed).setScale(1, RoundingMode.HALF_UP);
    }

    // ---- values

    /** Text stripped (null when blank); 400 {@code TEXT_TOO_LONG} past {@code max} characters. */
    public static String text(String value, int max) {
        if (value == null || value.isBlank()) return null;
        String v = value.strip();
        if (v.length() > max) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + max + " characters.", "TEXT_TOO_LONG");
        return v;
    }
}
