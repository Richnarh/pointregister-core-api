package com.pointregister.land.application;

import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;

/** The Land pack's rules: boundaries and their area, a parcel's flags, dates. No Spring, no database. */
public final class LandRules {
    /** Square metres in an acre. */
    private static final double ACRE = 4046.8564224;
    /** A lease ending within this many days is LEASE_ENDING. */
    public static final int LEASE_WARNING_DAYS = 90;
    /** A hearing within this many days is COURT_SOON. */
    public static final int COURT_WARNING_DAYS = 14;
    /** A parcel not visited for this many months is INSPECTION_DUE (the template's encroachment inspection). */
    public static final int PATROL_MONTHS = 6;
    /** A boundary's area further than this share from the recorded area is AREA_MISMATCH. */
    public static final double AREA_TOLERANCE = 0.10;

    public enum Flag {
        NO_BOUNDARY, AREA_MISMATCH, LEASE_ENDING, LEASE_EXPIRED, GROUND_RENT_OVERDUE, RATES_OVERDUE, IN_LITIGATION, COURT_SOON, ENCROACHED,
        INSPECTION_DUE
    }

    /** A corner of a boundary. */
    public record Point(double lat, double lng) {
    }

    /** What the flags are worked out from. */
    public record Parcel(List<Point> boundary, BigDecimal recordedAcres, LocalDate leaseExpiry, LocalDate groundRentDue, LocalDate ratesDue,
                         String litigation, LocalDate nextCourtDate, LocalDate lastVisited, boolean openEncroachment) {
    }

    private LandRules() {
    }

    /**
     * The boundary field: one corner a line, latitude then longitude ("5.603716, -0.187000"; commas, spaces or tabs
     * between). Blank lines skipped; a line that is not a point, or a point off the globe, is 400
     * {@code BOUNDARY_INVALID} naming the line.
     */
    public static List<Point> boundary(String text) {
        List<Point> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        String[] lines = text.split("\\R");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i].strip();
            if (line.isEmpty()) continue;
            String[] parts = line.split("[,;\\s]+");
            if (parts.length != 2) throw invalid(i + 1);
            try {
                double lat = Double.parseDouble(parts[0]);
                double lng = Double.parseDouble(parts[1]);
                if (lat < -90 || lat > 90 || lng < -180 || lng > 180) throw invalid(i + 1);
                out.add(new Point(lat, lng));
            } catch (NumberFormatException e) {
                throw invalid(i + 1);
            }
        }
        return out;
    }

    /** The boundary field read leniently (a parcel with a bad field is shown without its shape, not refused). */
    public static List<Point> boundaryOrEmpty(String text) {
        try {
            return boundary(text);
        } catch (ApiError e) {
            return List.of();
        }
    }

    private static ApiError invalid(int line) {
        return new ApiError(HttpStatus.BAD_REQUEST, "Line " + line + " of the boundary is not a point: give latitude and longitude, like 5.6037, -0.1870.",
                "BOUNDARY_INVALID");
    }

    /**
     * The area inside a boundary of three or more corners, in acres to two decimals: the corners projected flat around
     * their middle (fine for a parcel of a few square kilometres), then the shoelace formula. Null for fewer corners.
     */
    public static BigDecimal acres(List<Point> b) {
        if (b == null || b.size() < 3) return null;
        double meanLat = b.stream().mapToDouble(Point::lat).average().orElse(0);
        double mx = 111_320 * Math.cos(Math.toRadians(meanLat));
        double my = 110_540;
        double sum = 0;
        for (int i = 0; i < b.size(); i++) {
            Point p = b.get(i);
            Point q = b.get((i + 1) % b.size());
            sum += (p.lng() * mx) * (q.lat() * my) - (q.lng() * mx) * (p.lat() * my);
        }
        return BigDecimal.valueOf(Math.abs(sum) / 2 / ACRE).setScale(2, RoundingMode.HALF_UP);
    }

    /** A parcel's flags on a day. */
    public static List<Flag> flags(Parcel p, LocalDate today) {
        List<Flag> out = new ArrayList<>();
        BigDecimal measured = acres(p.boundary());
        if (measured == null) out.add(Flag.NO_BOUNDARY);
        else if (p.recordedAcres() != null && p.recordedAcres().signum() > 0
                && Math.abs(measured.doubleValue() - p.recordedAcres().doubleValue()) > p.recordedAcres().doubleValue() * AREA_TOLERANCE) {
            out.add(Flag.AREA_MISMATCH);
        }
        if (p.leaseExpiry() != null) {
            if (p.leaseExpiry().isBefore(today)) out.add(Flag.LEASE_EXPIRED);
            else if (!p.leaseExpiry().isAfter(today.plusDays(LEASE_WARNING_DAYS))) out.add(Flag.LEASE_ENDING);
        }
        if (p.groundRentDue() != null && p.groundRentDue().isBefore(today)) out.add(Flag.GROUND_RENT_OVERDUE);
        if (p.ratesDue() != null && p.ratesDue().isBefore(today)) out.add(Flag.RATES_OVERDUE);
        if (p.litigation() != null && Set.of("Pending", "On appeal").contains(p.litigation())) out.add(Flag.IN_LITIGATION);
        if (p.nextCourtDate() != null && !p.nextCourtDate().isBefore(today) && !p.nextCourtDate().isAfter(today.plusDays(COURT_WARNING_DAYS))) {
            out.add(Flag.COURT_SOON);
        }
        if (p.openEncroachment()) out.add(Flag.ENCROACHED);
        if (p.lastVisited() == null || p.lastVisited().isBefore(today.minusMonths(PATROL_MONTHS))) out.add(Flag.INSPECTION_DUE);
        return out;
    }

    /** The next due date once a year is paid: a year on from the due date the payment covers (that year's, at the latest due date's day). */
    public static LocalDate nextDue(LocalDate currentDue, int paidYear, LocalDate paidOn) {
        LocalDate base = currentDue != null ? currentDue : paidOn;
        LocalDate covered = base.withYear(paidYear);
        LocalDate next = covered.plusYears(1);
        return currentDue != null && currentDue.isAfter(next) ? currentDue : next;
    }

    /** The litigation the parcel shows given its hearings: Pending while one is to come; as it was otherwise. */
    public static String litigation(String current, boolean hearingToCome) {
        if (hearingToCome && (current == null || current.isBlank() || "None".equals(current) || "Settled".equals(current))) return "Pending";
        return current;
    }

    public static LocalDate date(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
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
}
