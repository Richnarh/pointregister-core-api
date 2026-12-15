package com.pointregister.stocktake.application;

import com.pointregister.exception.ApiError;
import com.pointregister.stocktake.domain.Stocktake;
import com.pointregister.stocktake.domain.StocktakeLine;
import com.pointregister.stocktake.domain.StocktakeScan;
import org.springframework.http.HttpStatus;

import java.util.*;

/** Stock-take decisions that need no database: what a scan means, what a line needs, which resolutions fit. */
public final class StocktakeRules {
    public static final int NAME_MAX = 120;
    public static final int NOTE_MAX = 1000;
    /** Most scans in one batch. */
    public static final int BATCH_MAX = 500;
    /** Most locations in a scope. */
    public static final int SCOPE_MAX = 200;

    private StocktakeRules() {
    }

    /** 400 {@code NAME_REQUIRED} when blank or too long. */
    public static String name(String name) {
        String n = name == null ? "" : name.trim();
        if (n.isEmpty() || n.length() > NAME_MAX) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Name the stock-take (at most " + NAME_MAX + " characters).", "NAME_REQUIRED");
        }
        return n;
    }

    /** A note as stored, null when blank; 400 {@code NOTE_TOO_LONG}. */
    public static String note(String note) {
        if (note == null || note.isBlank()) return null;
        String n = note.trim();
        if (n.length() > NOTE_MAX) throw new ApiError(HttpStatus.BAD_REQUEST, "A note is at most " + NOTE_MAX + " characters.", "NOTE_TOO_LONG");
        return n;
    }

    /** 409 {@code STOCKTAKE_WRONG_STATUS} unless the stock-take is in one of these statuses. */
    public static void requireStatus(Stocktake.Status status, Stocktake.Status... allowed) {
        if (!Arrays.asList(allowed).contains(status)) {
            throw new ApiError(HttpStatus.CONFLICT, "This stock-take is " + status.name().toLowerCase(Locale.ROOT) + ".",
                    "STOCKTAKE_WRONG_STATUS");
        }
    }

    /** Whether a code scanned is the asset's code or tag (spaces and case aside). */
    public static boolean codeMatches(String scanned, String code, String tagCode) {
        if (scanned == null) return false;
        String s = scanned.strip();
        return s.equalsIgnoreCase(code == null ? null : code.strip()) || s.equalsIgnoreCase(tagCode == null ? null : tagCode.strip());
    }

    /** A scan's client id: 400 {@code CLIENT_ID_REQUIRED} when blank or longer than 64. */
    public static String clientId(String clientId) {
        String c = clientId == null ? "" : clientId.trim();
        if (c.isEmpty() || c.length() > 64) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Every scan needs its own client id (at most 64 characters).", "CLIENT_ID_REQUIRED");
        }
        return c;
    }

    /**
     * What a scan of a known asset means. No line: the asset was not expected here (UNEXPECTED). A line already
     * counted: a REPEAT, changing nothing. A pending line: FOUND when scanned without a place or where it was
     * expected, else WRONG_LOCATION (an asset with no room found in one is in the wrong place too: it gets one).
     */
    public static StocktakeScan.Outcome outcome(StocktakeLine.Result line, UUID expectedLocation, UUID scannedLocation) {
        if (line == null) return StocktakeScan.Outcome.UNEXPECTED;
        if (line != StocktakeLine.Result.PENDING) return StocktakeScan.Outcome.REPEAT;
        if (scannedLocation == null || scannedLocation.equals(expectedLocation)) return StocktakeScan.Outcome.FOUND;
        return StocktakeScan.Outcome.WRONG_LOCATION;
    }

    /** The line's result after a scan with this outcome (a repeat keeps it). */
    public static StocktakeLine.Result resultOf(StocktakeScan.Outcome outcome, StocktakeLine.Result now) {
        return switch (outcome) {
            case FOUND -> StocktakeLine.Result.FOUND;
            case WRONG_LOCATION -> StocktakeLine.Result.WRONG_LOCATION;
            case UNEXPECTED -> StocktakeLine.Result.UNEXPECTED;
            case REPEAT, UNKNOWN_CODE -> now;
        };
    }

    /**
     * Whether a line must be reconciled before the stock-take closes: a difference (wrong location, unexpected,
     * missing), or an asset recorded as missing that was found.
     */
    public static boolean needsReconciling(StocktakeLine.Result result, boolean wasMissing) {
        return switch (result) {
            case WRONG_LOCATION, UNEXPECTED, MISSING -> true;
            case FOUND -> wasMissing;
            case PENDING -> false;
        };
    }

    /** The resolutions that fit a line; IGNORE always (with a reason). RELOCATE needs the asset in the counted branch. */
    public static Set<StocktakeLine.Resolution> allowed(StocktakeLine.Result result, boolean wasMissing, boolean sameBranch) {
        Set<StocktakeLine.Resolution> out = EnumSet.of(StocktakeLine.Resolution.IGNORE);
        switch (result) {
            case MISSING -> {
                if (!wasMissing) out.add(StocktakeLine.Resolution.MARK_MISSING);
            }
            case WRONG_LOCATION -> out.add(StocktakeLine.Resolution.RELOCATE);
            case UNEXPECTED -> {
                if (sameBranch) out.add(StocktakeLine.Resolution.RELOCATE);
            }
            case FOUND -> {
                if (wasMissing) out.add(StocktakeLine.Resolution.MARK_FOUND);
            }
            case PENDING -> out.clear();
        }
        return out;
    }

    /**
     * 400 {@code RESOLUTION_NOT_ALLOWED} unless the resolution fits the line ({@link #allowed}); 400
     * {@code NOTE_REQUIRED} to ignore a difference without saying why.
     */
    public static void requireResolution(StocktakeLine.Result result, boolean wasMissing, boolean sameBranch,
                                         StocktakeLine.Resolution resolution, String note) {
        if (resolution == null || !allowed(result, wasMissing, sameBranch).contains(resolution)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose one of " + allowed(result, wasMissing, sameBranch) + " for this line.",
                    "RESOLUTION_NOT_ALLOWED");
        }
        if (resolution == StocktakeLine.Resolution.IGNORE && note == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Say why this difference is left as it is.", "NOTE_REQUIRED");
        }
    }

    /** ST-2026-00007. */
    public static String number(int year, long n) {
        return String.format("ST-%d-%05d", year, n);
    }

    /** The counts of a stock-take's lines by result, every result present. */
    public static Map<StocktakeLine.Result, Long> counts(Collection<StocktakeLine.Result> results) {
        Map<StocktakeLine.Result, Long> out = new EnumMap<>(StocktakeLine.Result.class);
        for (StocktakeLine.Result r : StocktakeLine.Result.values()) out.put(r, 0L);
        for (StocktakeLine.Result r : results) out.merge(r, 1L, Long::sum);
        return out;
    }
}
