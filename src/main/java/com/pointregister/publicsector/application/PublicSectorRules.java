package com.pointregister.publicsector.application;

import com.pointregister.exception.ApiError;
import com.pointregister.publicsector.domain.BoardSurveyItem;
import com.pointregister.publicsector.domain.EmbossingCheck;
import org.springframework.http.HttpStatus;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;

/** The Public Sector pack's rules: embossing, GV plates, the board of survey. No Spring, no database. */
public final class PublicSectorRules {
    /** An embossing check older than this is due again. */
    public static final int EMBOSSING_MONTHS = 12;
    /** The template's GV plate pattern: GV 1234-20. */
    private static final Pattern GV = Pattern.compile("^GV ?[0-9]{1,5}[- ]?[A-Z0-9]{0,4}$");
    /** The PFM Act register's classes, in the register's order. */
    public static final List<String> PFM_CLASSES = List.of("Land", "Buildings", "Infrastructure", "Transport equipment", "Plant and machinery",
            "ICT equipment", "Office equipment", "Furniture and fittings");

    public enum EmbossingState { NOT_EMBOSSED, NEVER_CHECKED, MISMATCH, ILLEGIBLE, MISSING, DUE, OK }

    public enum VehicleFlag { NO_PLATE, PLATE_INVALID, DUPLICATE_PLATE, DUPLICATE_CHASSIS, INSURANCE_EXPIRED, ROADWORTHY_EXPIRED }

    private PublicSectorRules() {
    }

    /** Embossed numbers compared without spaces, dashes, slashes or case: "MOF/OE/2021/014" is "mofoe2021014". */
    public static String normalise(String number) {
        if (number == null) return null;
        String n = number.replaceAll("[\\s\\-/.]", "").toLowerCase(Locale.ROOT);
        return n.isEmpty() ? null : n;
    }

    /**
     * A check's result: as given when the checker says it was ILLEGIBLE or MISSING; otherwise MATCH or MISMATCH against
     * the register's embossed number. 400 {@code NUMBER_SEEN_REQUIRED} without a number seen or a result.
     */
    public static EmbossingCheck.Result result(String registered, String seen, EmbossingCheck.Result given) {
        if (given == EmbossingCheck.Result.ILLEGIBLE || given == EmbossingCheck.Result.MISSING) return given;
        if (normalise(seen) == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give the number seen, or say it was illegible or missing.", "NUMBER_SEEN_REQUIRED");
        }
        return Objects.equals(normalise(registered), normalise(seen)) ? EmbossingCheck.Result.MATCH : EmbossingCheck.Result.MISMATCH;
    }

    /** Where an asset's embossing stands, from its register number and its last check (date and result). */
    public static EmbossingState embossing(String registered, LocalDate lastChecked, EmbossingCheck.Result lastResult, LocalDate today) {
        if (normalise(registered) == null) return EmbossingState.NOT_EMBOSSED;
        if (lastChecked == null) return EmbossingState.NEVER_CHECKED;
        if (lastResult == EmbossingCheck.Result.MISMATCH) return EmbossingState.MISMATCH;
        if (lastResult == EmbossingCheck.Result.ILLEGIBLE) return EmbossingState.ILLEGIBLE;
        if (lastResult == EmbossingCheck.Result.MISSING) return EmbossingState.MISSING;
        if (lastChecked.isBefore(today.minusMonths(EMBOSSING_MONTHS))) return EmbossingState.DUE;
        return EmbossingState.OK;
    }

    /** A GV plate in the template's form (GV 1234-20); spaces and case forgiven. */
    public static boolean validPlate(String plate) {
        return plate != null && GV.matcher(plate.strip().toUpperCase(Locale.ROOT)).matches();
    }

    /** A plate or chassis as compared for duplicates: no spaces or dashes, upper case. */
    public static String plateKey(String v) {
        if (v == null || v.isBlank()) return null;
        return v.replaceAll("[\\s\\-]", "").toUpperCase(Locale.ROOT);
    }

    /** A vehicle's flags; {@code duplicatePlate}/{@code duplicateChassis}: another vehicle shares them. */
    public static List<VehicleFlag> vehicle(String plate, LocalDate insurance, LocalDate roadworthy, boolean duplicatePlate, boolean duplicateChassis,
                                            LocalDate today) {
        List<VehicleFlag> out = new ArrayList<>();
        if (plate == null || plate.isBlank()) out.add(VehicleFlag.NO_PLATE);
        else if (!validPlate(plate)) out.add(VehicleFlag.PLATE_INVALID);
        if (duplicatePlate) out.add(VehicleFlag.DUPLICATE_PLATE);
        if (duplicateChassis) out.add(VehicleFlag.DUPLICATE_CHASSIS);
        if (insurance != null && insurance.isBefore(today)) out.add(VehicleFlag.INSURANCE_EXPIRED);
        if (roadworthy != null && roadworthy.isBefore(today)) out.add(VehicleFlag.ROADWORTHY_EXPIRED);
        return out;
    }

    /** The keys (as {@link #plateKey}) found more than once. */
    public static Set<String> duplicates(Collection<String> values) {
        Map<String, Integer> seen = new HashMap<>();
        for (String v : values) {
            String k = plateKey(v);
            if (k != null) seen.merge(k, 1, Integer::sum);
        }
        Set<String> out = new HashSet<>();
        seen.forEach((k, n) -> {
            if (n > 1) out.add(k);
        });
        return out;
    }

    /** BOS-2026-00001. */
    public static String surveyNumber(int year, long n) {
        return "BOS-" + year + "-" + String.format(Locale.ROOT, "%05d", n);
    }

    /**
     * A finding with its recommendation, checked together: a missing asset is written off; a serviceable one kept or
     * transferred; disposal is for the unserviceable or obsolete. 400 {@code RECOMMENDATION_INVALID}.
     */
    public static void requireFits(BoardSurveyItem.Finding finding, BoardSurveyItem.Recommendation r) {
        if (finding == null || r == null) return;
        boolean ok = switch (finding) {
            case MISSING -> r == BoardSurveyItem.Recommendation.WRITE_OFF;
            case SERVICEABLE -> r == BoardSurveyItem.Recommendation.KEEP || r == BoardSurveyItem.Recommendation.TRANSFER;
            case REPAIRABLE -> r == BoardSurveyItem.Recommendation.REPAIR || r == BoardSurveyItem.Recommendation.TRANSFER
                    || r == BoardSurveyItem.Recommendation.DISPOSE_AUCTION;
            case UNSERVICEABLE, OBSOLETE -> r == BoardSurveyItem.Recommendation.DISPOSE_AUCTION || r == BoardSurveyItem.Recommendation.DISPOSE_SCRAP
                    || r == BoardSurveyItem.Recommendation.TRANSFER;
        };
        if (!ok) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "That recommendation does not follow from the finding " + finding.name().toLowerCase(Locale.ROOT) + ".",
                    "RECOMMENDATION_INVALID");
        }
    }

    /** The recommendation the board takes for a finding when none is given. */
    public static BoardSurveyItem.Recommendation defaultFor(BoardSurveyItem.Finding finding) {
        return switch (finding) {
            case SERVICEABLE -> BoardSurveyItem.Recommendation.KEEP;
            case REPAIRABLE -> BoardSurveyItem.Recommendation.REPAIR;
            case UNSERVICEABLE -> BoardSurveyItem.Recommendation.DISPOSE_AUCTION;
            case OBSOLETE -> BoardSurveyItem.Recommendation.DISPOSE_SCRAP;
            case MISSING -> BoardSurveyItem.Recommendation.WRITE_OFF;
        };
    }

    /** The disposal method a recommendation raises; null when it raises none. */
    public static String disposalMethod(BoardSurveyItem.Recommendation r) {
        return r == null ? null : switch (r) {
            case DISPOSE_AUCTION -> "AUCTION";
            case DISPOSE_SCRAP -> "SCRAP";
            case WRITE_OFF -> "WRITE_OFF";
            default -> null;
        };
    }

    public static LocalDate date(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            return LocalDate.parse(value.strip());
        } catch (DateTimeParseException e) {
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
