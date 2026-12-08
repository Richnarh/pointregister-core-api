package com.pointregister.business.application;

import com.pointregister.business.domain.EquipmentRequest;
import com.pointregister.business.domain.InsuranceClaim;
import com.pointregister.exception.ApiError;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** The General Business pack's rules: numbers, the steps of a request and a claim, a policy's status, amounts and text. */
public final class BusinessRules {
    /** A policy ending within this many days is EXPIRING. */
    public static final int EXPIRING_DAYS = 30;
    /** The insurance summary's "renewals coming up": policies ending within this many days. */
    public static final int RENEWAL_WINDOW_DAYS = 60;
    /** Assets one call may issue, cover or take. */
    public static final int MAX_ASSETS = 200;

    /** What a policy is on a day. */
    public enum PolicyStatus { UPCOMING, ACTIVE, EXPIRING, EXPIRED, CANCELLED }

    private static final Map<EquipmentRequest.Status, Set<EquipmentRequest.Status>> REQUEST_NEXT = Map.of(
            EquipmentRequest.Status.SUBMITTED, Set.of(EquipmentRequest.Status.APPROVED, EquipmentRequest.Status.DECLINED,
                    EquipmentRequest.Status.CANCELLED),
            EquipmentRequest.Status.APPROVED, Set.of(EquipmentRequest.Status.ORDERED, EquipmentRequest.Status.FULFILLED,
                    EquipmentRequest.Status.CANCELLED),
            EquipmentRequest.Status.ORDERED, Set.of(EquipmentRequest.Status.FULFILLED, EquipmentRequest.Status.CANCELLED));

    private static final Map<InsuranceClaim.Status, Set<InsuranceClaim.Status>> CLAIM_NEXT = Map.of(
            InsuranceClaim.Status.LODGED, Set.of(InsuranceClaim.Status.UNDER_ASSESSMENT, InsuranceClaim.Status.APPROVED,
                    InsuranceClaim.Status.REJECTED, InsuranceClaim.Status.WITHDRAWN),
            InsuranceClaim.Status.UNDER_ASSESSMENT, Set.of(InsuranceClaim.Status.APPROVED, InsuranceClaim.Status.REJECTED,
                    InsuranceClaim.Status.WITHDRAWN),
            InsuranceClaim.Status.APPROVED, Set.of(InsuranceClaim.Status.SETTLED));

    private BusinessRules() {
    }

    /** A request's, claim's or clearance's number: ER-2026-00001, IC-2026-00001, LC-2026-00001. */
    public static String number(String prefix, int year, long seq) {
        return prefix + "-" + year + "-" + String.format(Locale.ROOT, "%05d", seq);
    }

    /** 409 {@code STATUS_INVALID} unless a request may go from one status to the other. */
    public static void requireStep(EquipmentRequest.Status from, EquipmentRequest.Status to) {
        if (!REQUEST_NEXT.getOrDefault(from, Set.of()).contains(to)) {
            throw new ApiError(HttpStatus.CONFLICT, "A " + word(from.name()) + " request cannot become " + word(to.name()) + ".", "STATUS_INVALID");
        }
    }

    /** 409 {@code STATUS_INVALID} unless a claim may go from one status to the other. */
    public static void requireStep(InsuranceClaim.Status from, InsuranceClaim.Status to) {
        if (!CLAIM_NEXT.getOrDefault(from, Set.of()).contains(to)) {
            throw new ApiError(HttpStatus.CONFLICT, "A " + word(from.name()) + " claim cannot become " + word(to.name()) + ".", "STATUS_INVALID");
        }
    }

    /** Whether a request is still waiting for its equipment. */
    public static boolean open(EquipmentRequest.Status s) {
        return s == EquipmentRequest.Status.SUBMITTED || s == EquipmentRequest.Status.APPROVED || s == EquipmentRequest.Status.ORDERED;
    }

    /** Whether a claim is still being dealt with. */
    public static boolean open(InsuranceClaim.Status s) {
        return s == InsuranceClaim.Status.LODGED || s == InsuranceClaim.Status.UNDER_ASSESSMENT || s == InsuranceClaim.Status.APPROVED;
    }

    /** An open request past the day it was needed by. */
    public static boolean overdue(EquipmentRequest.Status s, LocalDate neededBy, LocalDate today) {
        return open(s) && neededBy != null && neededBy.isBefore(today);
    }

    /** What a policy is on {@code today}: cancelled, not started, past its end, ending within 30 days, or active. */
    public static PolicyStatus policyStatus(LocalDate startsOn, LocalDate endsOn, LocalDate cancelledOn, LocalDate today) {
        if (cancelledOn != null && !cancelledOn.isAfter(today)) return PolicyStatus.CANCELLED;
        if (endsOn.isBefore(today)) return PolicyStatus.EXPIRED;
        if (startsOn.isAfter(today)) return PolicyStatus.UPCOMING;
        if (!endsOn.isAfter(today.plusDays(EXPIRING_DAYS))) return PolicyStatus.EXPIRING;
        return PolicyStatus.ACTIVE;
    }

    /** Whether the policy covers that day: within its period and before it was cancelled. */
    public static boolean covers(LocalDate startsOn, LocalDate endsOn, LocalDate cancelledOn, LocalDate day) {
        return !day.isBefore(startsOn) && !day.isAfter(endsOn) && (cancelledOn == null || day.isBefore(cancelledOn));
    }

    /** Days from today to the policy's end (negative once past it). */
    public static long daysTo(LocalDate endsOn, LocalDate today) {
        return ChronoUnit.DAYS.between(today, endsOn);
    }

    /**
     * A renewal's period: from the day after the old one ends (or {@code startsOn}) for as long as the old one ran
     * (or to {@code endsOn}). 400 {@code PERIOD_INVALID} when it ends on or before it starts.
     */
    public static LocalDate[] renewalPeriod(LocalDate oldStart, LocalDate oldEnd, LocalDate startsOn, LocalDate endsOn) {
        LocalDate start = startsOn != null ? startsOn : oldEnd.plusDays(1);
        LocalDate end = endsOn != null ? endsOn : start.plusDays(ChronoUnit.DAYS.between(oldStart, oldEnd));
        period(start, end);
        return new LocalDate[]{start, end};
    }

    /** 400 {@code PERIOD_INVALID} unless the period ends after it starts and lasts at most 10 years. */
    public static void period(LocalDate startsOn, LocalDate endsOn) {
        if (startsOn == null || endsOn == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the start and end of the cover.", "PERIOD_REQUIRED");
        if (!endsOn.isAfter(startsOn) || endsOn.isAfter(startsOn.plusYears(10))) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The cover ends after it starts, within 10 years.", "PERIOD_INVALID");
        }
    }

    /** An amount of money: 0 or more, below a billion, at most two decimals. 400 {@code AMOUNT_INVALID}. */
    public static BigDecimal money(BigDecimal v) {
        if (v == null) return null;
        if (v.signum() < 0 || v.compareTo(new BigDecimal("1000000000")) >= 0 || v.stripTrailingZeros().scale() > 2) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Amounts are 0 or more, below 1,000,000,000, with at most 2 decimals.", "AMOUNT_INVALID");
        }
        return v.setScale(2, RoundingMode.UNNECESSARY);
    }

    /** A sum insured: as {@link #money}, up to 100,000,000,000,000. */
    public static BigDecimal sumInsured(BigDecimal v) {
        if (v == null) return null;
        if (v.signum() < 0 || v.compareTo(new BigDecimal("100000000000000")) >= 0 || v.stripTrailingZeros().scale() > 2) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A sum insured is 0 or more, with at most 2 decimals.", "AMOUNT_INVALID");
        }
        return v.setScale(2, RoundingMode.UNNECESSARY);
    }

    /** A three-letter currency code, upper case; {@code fallback} when blank. 400 {@code CURRENCY_INVALID}. */
    public static String currency(String c, String fallback) {
        String v = JavaUtils.trimToNull(c);
        if (v == null) return fallback;
        v = v.toUpperCase(Locale.ROOT);
        if (!v.matches("[A-Z]{3}")) throw new ApiError(HttpStatus.BAD_REQUEST, "A currency is a three-letter code such as GHS.", "CURRENCY_INVALID");
        return v;
    }

    /** Trimmed text of at most {@code max} characters; blank is null. 400 {@code TEXT_TOO_LONG}. */
    public static String text(String s, int max) {
        String t = JavaUtils.trimToNull(s);
        if (t != null && t.length() > max) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + max + " characters.", "TEXT_TOO_LONG");
        return t;
    }

    /** Text that must be given: 400 {@code code} when blank. */
    public static String required(String s, int max, String what, String code) {
        String t = text(s, max);
        if (t == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the " + what + ".", code);
        return t;
    }

    /** A request's quantity: 1 by default, at most 50. 400 {@code QUANTITY_INVALID}. */
    public static int quantity(Integer q) {
        int v = q == null ? 1 : q;
        if (v < 1 || v > 50) throw new ApiError(HttpStatus.BAD_REQUEST, "Between 1 and 50.", "QUANTITY_INVALID");
        return v;
    }

    /** The assets of a call, each once, in order. 400 {@code ASSETS_REQUIRED}, {@code TOO_MANY_ASSETS}. */
    public static List<UUID> assets(Collection<UUID> ids) {
        if (ids == null || ids.stream().noneMatch(Objects::nonNull)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose at least one asset.", "ASSETS_REQUIRED");
        }
        Set<UUID> out = new LinkedHashSet<>();
        for (UUID id : ids) if (id != null) out.add(id);
        if (out.size() > MAX_ASSETS) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + MAX_ASSETS + " assets at a time.", "TOO_MANY_ASSETS");
        return List.copyOf(out);
    }

    /** 400 {@code DATE_IN_FUTURE} when the day has not come yet; today when null. */
    public static LocalDate past(LocalDate on, LocalDate today) {
        if (on == null) return today;
        if (on.isAfter(today)) throw new ApiError(HttpStatus.BAD_REQUEST, "That day has not come yet.", "DATE_IN_FUTURE");
        return on;
    }

    /** 400 {@code DATE_INVALID} when {@code on} comes before {@code first}. */
    public static LocalDate notBefore(LocalDate on, LocalDate first, String what) {
        if (on != null && first != null && on.isBefore(first)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "That day comes before " + what + " (" + first + ").", "DATE_INVALID");
        }
        return on;
    }

    /** Average of whole days, one decimal; null of none. */
    public static BigDecimal average(long totalDays, long count) {
        if (count <= 0) return null;
        return BigDecimal.valueOf(totalDays).divide(BigDecimal.valueOf(count), 1, RoundingMode.HALF_UP);
    }

    /** "UNDER_ASSESSMENT" as "under assessment". */
    public static String word(String code) {
        return code.toLowerCase(Locale.ROOT).replace('_', ' ');
    }
}
