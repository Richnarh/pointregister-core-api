package com.pointregister.agriculture.application;

import com.pointregister.agriculture.domain.Season;
import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.EnumSet;
import java.util.Set;

/** The Agriculture pack's rules: a season's steps and flags, yields, and a machine's share of a window. No Spring, no database. */
public final class AgricultureRules {
    /** A harvest within this many days is flagged. */
    public static final int HARVEST_SOON_DAYS = 14;

    public enum SeasonFlag { LATE_PLANTING, HARVEST_DUE, HARVEST_OVERDUE, TASK_OVERDUE }

    private AgricultureRules() {
    }

    /** A season's flags on {@code today}. */
    public static Set<SeasonFlag> seasonFlags(Season.Status status, LocalDate plantOn, LocalDate harvestOn, boolean taskOverdue, LocalDate today) {
        Set<SeasonFlag> f = EnumSet.noneOf(SeasonFlag.class);
        if (status == Season.Status.PLANNED && plantOn != null && plantOn.isBefore(today)) f.add(SeasonFlag.LATE_PLANTING);
        if (status == Season.Status.PLANTED && harvestOn != null) {
            if (harvestOn.isBefore(today)) f.add(SeasonFlag.HARVEST_OVERDUE);
            else if (!harvestOn.isAfter(today.plusDays(HARVEST_SOON_DAYS))) f.add(SeasonFlag.HARVEST_DUE);
        }
        if (taskOverdue && (status == Season.Status.PLANNED || status == Season.Status.PLANTED)) f.add(SeasonFlag.TASK_OVERDUE);
        return f;
    }

    /** The days of {@code from}..{@code to} (inclusive) a span {@code start}..{@code end} (inclusive) covers. */
    public static int overlapDays(LocalDate start, LocalDate end, LocalDate from, LocalDate to) {
        LocalDate a = start.isAfter(from) ? start : from;
        LocalDate b = end.isBefore(to) ? end : to;
        return b.isBefore(a) ? 0 : (int) (b.toEpochDay() - a.toEpochDay() + 1);
    }

    /** A share in percent, one decimal; zero of nothing. */
    public static BigDecimal percent(long part, long whole) {
        if (whole <= 0) return BigDecimal.ZERO.setScale(1, RoundingMode.HALF_UP);
        return BigDecimal.valueOf(part * 100L).divide(BigDecimal.valueOf(whole), 1, RoundingMode.HALF_UP);
    }

    /** Tonnes a hectare, two decimals; null without both. */
    public static BigDecimal perHectare(BigDecimal tonnes, BigDecimal hectares) {
        if (tonnes == null || hectares == null || hectares.signum() <= 0) return null;
        return tonnes.divide(hectares, 2, RoundingMode.HALF_UP);
    }

    /** A season moves PLANNED to PLANTED to HARVESTED, and to ABANDONED while not harvested (409 {@code STATUS_INVALID}). */
    public static void requireStep(Season.Status from, Season.Status to) {
        boolean ok = switch (to) {
            case PLANTED -> from == Season.Status.PLANNED;
            case HARVESTED -> from == Season.Status.PLANTED;
            case ABANDONED -> from == Season.Status.PLANNED || from == Season.Status.PLANTED;
            case PLANNED -> false;
        };
        if (!ok) throw new ApiError(HttpStatus.CONFLICT, "A " + from.name().toLowerCase() + " season cannot become " + to.name().toLowerCase() + ".",
                "STATUS_INVALID");
    }

    public static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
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

    public static LocalDate date(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return LocalDate.parse(value.strip().length() > 10 ? value.strip().substring(0, 10) : value.strip());
        } catch (RuntimeException e) {
            return null;
        }
    }
}
