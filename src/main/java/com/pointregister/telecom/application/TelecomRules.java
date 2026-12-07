package com.pointregister.telecom.application;

import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * The Telecom pack's rules: positions in a rack (heights, faces, overlaps, free runs), the state of equipment at a
 * customer's premises, and the state of vendor support. No Spring, no database.
 */
public final class TelecomRules {
    /** A rack's height when its Height in U is not recorded. */
    public static final int DEFAULT_RACK_HEIGHT = 42;
    /** The tallest rack and the tallest item the template allows (U). */
    public static final int MAX_U = 60;
    /** A customer contract ending within this many days is ENDING. */
    public static final int CONTRACT_WARNING_DAYS = 30;
    /** Equipment still out this many days after its contract ended is OVERDUE. */
    public static final int RECOVERY_GRACE_DAYS = 30;
    /** Vendor support ending within this many days is ENDING. */
    public static final int SUPPORT_WARNING_DAYS = 180;

    /** Which side of the rack an item takes: the front, the rear, or the full depth (both). */
    public enum Face { FRONT, REAR, FULL }

    /** Where equipment at a customer's premises stands. */
    public enum CpeState {
        /** Installed, its contract running (or with no end). */
        INSTALLED,
        /** Installed, its contract ending within {@link #CONTRACT_WARNING_DAYS} days. */
        ENDING,
        /** To come back: its contract has ended, or a recovery was asked for. */
        TO_RECOVER,
        /** Still out past the recovery's due date, or {@link #RECOVERY_GRACE_DAYS} days after its contract ended. */
        OVERDUE,
        RECOVERED,
        LOST
    }

    /** Vendor support of a device. */
    public enum SupportState { SUPPORTED, ENDING, ENDED, NO_DATE }

    /** What is to be done about equipment whose support ends. */
    public enum Decision { REPLACE, EXTEND_SUPPORT, RETIRE, ACCEPT_RISK }

    /** One item in a rack: units {@code from} to {@code from + units - 1}, on a face. */
    public record Slot(UUID id, int from, int units, Face face) {
        public int to() {
            return from + units - 1;
        }
    }

    private TelecomRules() {
    }

    // ---- racks

    /** A height in U from a field's text: 1 to {@link #MAX_U}, or null when missing or not a whole number in range. */
    public static Integer units(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            BigDecimal v = new BigDecimal(value.strip());
            if (v.stripTrailingZeros().scale() > 0) return null;
            int n = v.intValueExact();
            return n >= 1 && n <= MAX_U ? n : null;
        } catch (NumberFormatException | ArithmeticException e) {
            return null;
        }
    }

    /** 400 {@code POSITION_INVALID} unless the item starts at U1 or above and ends within the rack's height. */
    public static void requireFits(int from, int units, int height) {
        if (units < 1 || units > MAX_U) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "An item is 1 to " + MAX_U + " U tall.", "POSITION_INVALID");
        }
        if (from < 1 || from + units - 1 > height) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The rack has positions U1 to U" + height + ": an item of " + units + " U at U" + from
                    + " does not fit.", "POSITION_INVALID");
        }
    }

    /** Whether two faces collide: the same face, or either takes the full depth. */
    public static boolean collide(Face a, Face b) {
        return a == Face.FULL || b == Face.FULL || a == b;
    }

    /** The items an item at {@code from} of {@code units} on {@code face} would overlap (the one {@code except} left out). */
    public static List<Slot> overlaps(List<Slot> mounted, int from, int units, Face face, UUID except) {
        int to = from + units - 1;
        return mounted.stream().filter(s -> !s.id().equals(except)).filter(s -> collide(s.face(), face))
                .filter(s -> s.from() <= to && from <= s.to()).toList();
    }

    /** How many units of a face are taken (a full-depth item takes both faces). */
    public static int used(List<Slot> mounted, Face face, int height) {
        return taken(mounted, face, height).cardinality();
    }

    /** The free runs of a face, bottom up: each {@code [from, to]}. */
    public static List<int[]> freeRuns(List<Slot> mounted, Face face, int height) {
        BitSet taken = taken(mounted, face, height);
        List<int[]> out = new ArrayList<>();
        int u = 1;
        while (u <= height) {
            if (taken.get(u)) {
                u++;
                continue;
            }
            int start = u;
            while (u <= height && !taken.get(u)) u++;
            out.add(new int[]{start, u - 1});
        }
        return out;
    }

    private static BitSet taken(List<Slot> mounted, Face face, int height) {
        BitSet b = new BitSet(height + 1);
        for (Slot s : mounted) {
            if (!collide(s.face(), face)) continue;
            for (int u = Math.max(1, s.from()); u <= Math.min(height, s.to()); u++) b.set(u);
        }
        return b;
    }

    /** Percentage of a rack's units taken on its fuller face, one decimal. */
    public static BigDecimal percentFull(List<Slot> mounted, int height) {
        if (height <= 0) return BigDecimal.ZERO;
        int used = Math.max(used(mounted, Face.FRONT, height), used(mounted, Face.REAR, height));
        return BigDecimal.valueOf(used * 100.0 / height).setScale(1, RoundingMode.HALF_UP);
    }

    // ---- customer premises equipment

    /** Where equipment at a customer's premises stands today. */
    public static CpeState cpeState(String status, LocalDate contractEnd, LocalDate recoveryDue, LocalDate today) {
        if ("RECOVERED".equals(status)) return CpeState.RECOVERED;
        if ("LOST".equals(status)) return CpeState.LOST;
        if ("RECOVERY_DUE".equals(status)) {
            if (recoveryDue != null && recoveryDue.isBefore(today)) return CpeState.OVERDUE;
            if (recoveryDue == null && contractEnd != null && contractEnd.plusDays(RECOVERY_GRACE_DAYS).isBefore(today)) return CpeState.OVERDUE;
            return CpeState.TO_RECOVER;
        }
        if (contractEnd == null) return CpeState.INSTALLED;
        if (contractEnd.plusDays(RECOVERY_GRACE_DAYS).isBefore(today)) return CpeState.OVERDUE;
        if (contractEnd.isBefore(today)) return CpeState.TO_RECOVER;
        if (!contractEnd.isAfter(today.plusDays(CONTRACT_WARNING_DAYS))) return CpeState.ENDING;
        return CpeState.INSTALLED;
    }

    public static String cpeNumber(int year, long n) {
        return String.format(Locale.ROOT, "CPE-%d-%05d", year, n);
    }

    // ---- vendor support

    /** Support today, from its end (or the extension bought, whichever is later). */
    public static SupportState supportState(LocalDate endOfSupport, LocalDate extendedUntil, LocalDate today) {
        LocalDate end = later(endOfSupport, extendedUntil);
        if (end == null) return SupportState.NO_DATE;
        if (end.isBefore(today)) return SupportState.ENDED;
        if (!end.isAfter(today.plusDays(SUPPORT_WARNING_DAYS))) return SupportState.ENDING;
        return SupportState.SUPPORTED;
    }

    public static LocalDate later(LocalDate a, LocalDate b) {
        if (a == null) return b;
        if (b == null) return a;
        return a.isAfter(b) ? a : b;
    }

    // ---- values

    /** A date from a field's text (yyyy-MM-dd), or null. */
    public static LocalDate date(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return LocalDate.parse(value.strip().length() > 10 ? value.strip().substring(0, 10) : value.strip());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** Text stripped (null when blank); 400 {@code code} past {@code max} characters. */
    public static String text(String value, int max, String code) {
        if (value == null || value.isBlank()) return null;
        String v = value.strip();
        if (v.length() > max) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + max + " characters.", code);
        return v;
    }

    /** An amount: 0 or more, at most 2 decimals and 12 digits before them (400 {@code AMOUNT_INVALID}); null stays null. */
    public static BigDecimal money(BigDecimal v) {
        if (v == null) return null;
        if (v.signum() < 0 || v.stripTrailingZeros().scale() > 2 || v.compareTo(new BigDecimal("999999999999.99")) > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Amounts are 0 or more, with at most 2 decimals.", "AMOUNT_INVALID");
        }
        return v.setScale(2, RoundingMode.UNNECESSARY);
    }

    /** A position both given or both left out, in range (400 {@code POSITION_INVALID}); scaled to 6 decimals. */
    public static BigDecimal[] position(BigDecimal lat, BigDecimal lng) {
        if (lat == null && lng == null) return null;
        if (lat == null || lng == null || lat.abs().compareTo(BigDecimal.valueOf(90)) > 0 || lng.abs().compareTo(BigDecimal.valueOf(180)) > 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give a latitude (-90 to 90) and a longitude (-180 to 180), or neither.", "POSITION_INVALID");
        }
        return new BigDecimal[]{lat.setScale(6, RoundingMode.HALF_UP), lng.setScale(6, RoundingMode.HALF_UP)};
    }
}
