package com.pointregister.hospitality.application;

import com.pointregister.exception.ApiError;
import com.pointregister.hospitality.domain.GuestDamage;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/** The Hospitality pack's rules: a room's flags, a guest damage charge's steps, the linen against its par level. No Spring, no database. */
public final class HospitalityRules {
    private HospitalityRules() {
    }

    /** What needs doing in a room. */
    public enum RoomFlag { CHECKLIST_DUE, CHECKLIST_FAILED, DAMAGE_OPEN, ITEM_BROKEN }

    /**
     * A room's flags: its checklist is due when none has been completed, or the last was completed more than
     * {@code everyDays} days ago; failed when the last completed one failed; damage open while a guest's charge is not
     * paid or waived; an item broken when one is in poor or broken condition or away for repair.
     */
    public static Set<RoomFlag> roomFlags(LocalDate lastChecked, boolean lastFailed, int everyDays, int damageOpen, int itemsBroken,
                                          LocalDate today) {
        Set<RoomFlag> flags = EnumSet.noneOf(RoomFlag.class);
        if (lastChecked == null || lastChecked.plusDays(everyDays).isBefore(today)) flags.add(RoomFlag.CHECKLIST_DUE);
        if (lastChecked != null && lastFailed) flags.add(RoomFlag.CHECKLIST_FAILED);
        if (damageOpen > 0) flags.add(RoomFlag.DAMAGE_OPEN);
        if (itemsBroken > 0) flags.add(RoomFlag.ITEM_BROKEN);
        return flags;
    }

    /** When the room's next checklist is due: today when it has never been checked. */
    public static LocalDate checklistDue(LocalDate lastChecked, int everyDays, LocalDate today) {
        return lastChecked == null ? today : lastChecked.plusDays(everyDays);
    }

    /** OPEN becomes CHARGED (on the guest's bill) or WAIVED; CHARGED becomes PAID or WAIVED. 409 {@code STATUS_INVALID} otherwise. */
    public static void requireStep(GuestDamage.Status from, GuestDamage.Status to) {
        boolean ok = switch (from) {
            case OPEN -> to == GuestDamage.Status.CHARGED || to == GuestDamage.Status.WAIVED;
            case CHARGED -> to == GuestDamage.Status.PAID || to == GuestDamage.Status.WAIVED;
            case PAID, WAIVED -> false;
        };
        if (!ok) {
            throw new ApiError(HttpStatus.CONFLICT, "A charge that is " + from.name().toLowerCase(Locale.ROOT) + " cannot become "
                    + to.name().toLowerCase(Locale.ROOT) + ".", "STATUS_INVALID");
        }
    }

    /** A guest damage charge's number: GD-2026-00042. */
    public static String number(int year, long seq) {
        return "GD-" + year + "-" + String.format(Locale.ROOT, "%05d", seq);
    }

    /** How many short of the par level (none when at or above it, or with no par level). */
    public static int shortfall(int quantity, Integer par) {
        return par == null ? 0 : Math.max(0, par - quantity);
    }

    /** The quantity as a share of the par level, one decimal; null with no par level. */
    public static BigDecimal parPercent(int quantity, Integer par) {
        if (par == null || par == 0) return null;
        return BigDecimal.valueOf(quantity * 100L).divide(BigDecimal.valueOf(par), 1, RoundingMode.HALF_UP);
    }

    /** A charge of so many items at the guest charge each; null when the item has no guest charge. */
    public static BigDecimal charge(BigDecimal each, int quantity) {
        return each == null ? null : each.multiply(BigDecimal.valueOf(quantity)).setScale(2, RoundingMode.HALF_UP);
    }

    /** A whole number from an attribute's text; null when blank or not a number. */
    public static Integer integer(String v) {
        if (v == null || v.isBlank()) return null;
        try {
            return new BigDecimal(v.strip()).intValue();
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public static BigDecimal decimal(String v) {
        if (v == null || v.isBlank()) return null;
        try {
            return new BigDecimal(v.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Trimmed text, null when blank; 400 {@code code} when longer than {@code max}. */
    public static String text(String v, int max, String code) {
        if (v == null || v.isBlank()) return null;
        String s = v.strip();
        if (s.length() > max) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + max + " characters.", code);
        return s;
    }

    public static String required(String v, int max, String code, String message) {
        String s = text(v, max, "TEXT_TOO_LONG");
        if (s == null) throw new ApiError(HttpStatus.BAD_REQUEST, message, code);
        return s;
    }
}
