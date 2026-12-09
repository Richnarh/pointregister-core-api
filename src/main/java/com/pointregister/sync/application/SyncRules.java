package com.pointregister.sync.application;

import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The rules of the sync API that need no database: cursors, app versions, device times, offline edits, scope. */
public final class SyncRules {
    /** Device times further ahead than this are refused. */
    public static final Duration MAX_FUTURE = Duration.ofHours(24);
    public static final int DEFAULT_LIMIT = 500;
    public static final int MAX_LIMIT = 1000;
    public static final int MAX_ACTIONS = 200;
    public static final int DEFAULT_BLOCK = 50;
    public static final int MAX_BLOCK = 500;
    public static final int MAX_OPEN_BLOCKS = 20;
    public static final Duration BLOCK_LIFETIME = Duration.ofDays(30);
    /** Deletes (tombstones) are kept this long; a device away longer downloads everything again. */
    public static final Duration TOMBSTONE_RETENTION = Duration.ofDays(90);
    /** A revoked session is remembered past the life of its longest token (a 30-day refresh token). */
    public static final Duration REVOKED_SESSION_RETENTION = Duration.ofDays(31);

    private static final Pattern CURSOR = Pattern.compile("^(\\d{1,19})\\.(\\d{1,19})$");
    private static final Pattern VERSION = Pattern.compile("^(\\d{1,6})(?:\\.(\\d{1,6}))?(?:\\.(\\d{1,6}))?(?:[-+].*)?$");
    /**
     * The values of an asset an offline edit may set (those of the web's edit). Not the branch (a movement moves it),
     * the sector (it follows the category) or the currency.
     */
    static final Set<String> EDITABLE = Set.of("categoryId", "locationId", "custodianMembershipId", "code", "tagCode", "name",
            "description", "status", "acquiredCondition", "currentCondition", "acquisitionDate", "acquisitionCost", "supplier",
            "invoiceNumber", "inServiceDate", "usefulLifeMonths");

    private SyncRules() {
    }

    // ---- cursors

    /**
     * A place in the change feed: the writing transaction and the change number of the last row handed out. Rows are
     * read in that order, so a page never skips a row of a transaction that commits later.
     */
    public record Cursor(long txid, long seq) {
        public static final Cursor START = new Cursor(0, 0);

        @Override
        public String toString() {
            return txid + "." + seq;
        }
    }

    /**
     * Whether the server last answered this device from the start (a reset, or never synced): a device then asking
     * from a later cursor missed that answer and must start again.
     */
    public static boolean resetPending(String lastCursor) {
        return lastCursor == null || Cursor.START.toString().equals(lastCursor);
    }

    /** The cursor sent ({@code null}, blank or "0": from the start). 400 {@code CURSOR_INVALID}. */
    public static Cursor cursor(String since) {
        if (since == null || since.isBlank() || since.trim().equals("0")) return Cursor.START;
        Matcher m = CURSOR.matcher(since.trim());
        if (!m.matches()) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the cursor the last sync returned.", "CURSOR_INVALID");
        try {
            return new Cursor(Long.parseLong(m.group(1)), Long.parseLong(m.group(2)));
        } catch (NumberFormatException e) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Send the cursor the last sync returned.", "CURSOR_INVALID");
        }
    }

    /** The page size asked for, within 1..{@value #MAX_LIMIT} (default {@value #DEFAULT_LIMIT}). */
    public static int limit(Integer limit) {
        if (limit == null) return DEFAULT_LIMIT;
        return Math.clamp(limit, 1, MAX_LIMIT);
    }

    // ---- app versions

    /** Whether the version is a valid app version ("1", "1.4", "1.4.2", optionally "-beta" or "+42" after it). */
    public static boolean validVersion(String version) {
        return version != null && version.length() <= 40 && VERSION.matcher(version.trim()).matches();
    }

    /** Compares two app versions by major, minor and patch (missing parts are 0; what follows - or + is ignored). */
    public static int compareVersions(String a, String b) {
        int[] x = parts(a);
        int[] y = parts(b);
        for (int i = 0; i < 3; i++) {
            if (x[i] != y[i]) return Integer.compare(x[i], y[i]);
        }
        return 0;
    }

    /** Whether the app is older than the oldest version still supported. */
    public static boolean belowMinimum(String appVersion, String minimum) {
        return minimum != null && !minimum.isBlank() && compareVersions(appVersion, minimum) < 0;
    }

    private static int[] parts(String version) {
        Matcher m = VERSION.matcher(version == null ? "" : version.trim());
        if (!m.matches()) throw new IllegalArgumentException("Not an app version: " + version);
        int[] out = new int[3];
        for (int i = 0; i < 3; i++) out[i] = m.group(i + 1) == null ? 0 : Integer.parseInt(m.group(i + 1));
        return out;
    }

    // ---- device times

    /**
     * When the action happened on the device: the time sent, or now when none was sent. 400
     * {@code OCCURRED_AT_IN_FUTURE} more than {@link #MAX_FUTURE} ahead of the server.
     */
    public static OffsetDateTime occurredAt(OffsetDateTime sent, OffsetDateTime now) {
        if (sent == null) return now;
        if (sent.isAfter(now.plus(MAX_FUTURE))) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The device's time is more than 24 hours ahead. Check its clock.",
                    "OCCURRED_AT_IN_FUTURE");
        }
        return sent;
    }

    // ---- offline edits of an asset

    /**
     * An offline edit, field by field, named as the asset's ledger names them: {@code name}, {@code locationId},
     * {@code attributes.<key>}. A cleared value ({@code clear}) is a null. 400 {@code FIELD_NOT_EDITABLE} for a value
     * that cannot be edited this way.
     */
    public static Map<String, JsonNode> fields(JsonNode data) {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        if (data == null || !data.isObject()) return out;
        for (String key : data.propertyNames()) {
            JsonNode value = data.get(key);
            if (key.equals("clear")) continue;
            if (key.equals("attributes")) {
                if (value != null && value.isObject()) {
                    for (String attribute : value.propertyNames()) out.put("attributes." + attribute, value.get(attribute));
                }
                continue;
            }
            if (!EDITABLE.contains(key)) {
                throw new ApiError(HttpStatus.BAD_REQUEST, key + " cannot be changed from a device.", "FIELD_NOT_EDITABLE");
            }
            if (value != null && !value.isNull()) out.put(key, value);
        }
        JsonNode clear = data.get("clear");
        if (clear != null && clear.isArray()) {
            for (JsonNode name : clear) {
                if (!EDITABLE.contains(name.asString())) {
                    throw new ApiError(HttpStatus.BAD_REQUEST, name.asString() + " cannot be cleared from a device.", "FIELD_NOT_EDITABLE");
                }
                out.put(name.asString(), JsonNodeFactory.instance.nullNode());
            }
        }
        return out;
    }

    /**
     * The fields of an offline edit that also changed on the server since the device read the asset ({@code changed};
     * null when the server cannot tell, so every field counts as changed).
     */
    public static Set<String> overlapping(Collection<String> fields, Set<String> changed) {
        Set<String> out = new TreeSet<>();
        for (String f : fields) {
            if (changed == null || changed.contains(f)) out.add(f);
        }
        return out;
    }

    /**
     * The asset change (as {@code AssetService.AssetChange} reads it) that sets these fields at {@code version}.
     * Attributes are merged into the asset's {@code currentAttributes}, as a change replaces the whole object.
     */
    public static ObjectNode change(Map<String, JsonNode> fields, long version, JsonNode currentAttributes) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        out.put("version", version);
        ObjectNode attributes = null;
        List<String> clear = new ArrayList<>();
        for (var e : fields.entrySet()) {
            String key = e.getKey();
            JsonNode value = e.getValue();
            if (key.startsWith("attributes.")) {
                if (attributes == null) {
                    attributes = currentAttributes != null && currentAttributes.isObject()
                            ? ((ObjectNode) currentAttributes).deepCopy() : JsonNodeFactory.instance.objectNode();
                }
                String attribute = key.substring("attributes.".length());
                if (value == null || value.isNull()) attributes.remove(attribute);
                else attributes.set(attribute, value);
            } else if (value == null || value.isNull()) {
                clear.add(key);
            } else {
                out.set(key, value);
            }
        }
        if (attributes != null) out.set("attributes", attributes);
        if (!clear.isEmpty()) {
            var array = out.putArray("clear");
            clear.forEach(array::add);
        }
        return out;
    }

    // ---- what a device may see

    /**
     * The branches (by id) and sectors a device was synced for; {@code allBranches}: every branch, now and later.
     * Sectors are always listed: those the member reaches that the organisation has active. Ids, not paths: a branch
     * moved into or out of the member's part of the tree changes the scope, so its rows arrive or leave with it.
     */
    public record Scope(boolean allBranches, Set<String> branches, boolean allSectors, Set<String> sectors) {
        public Scope {
            branches = allBranches ? Set.of() : Set.copyOf(branches);
            sectors = allSectors ? Set.of() : Set.copyOf(sectors);
        }

        /** Whether this scope reaches something the earlier one did not (the device then downloads everything again). */
        public boolean gainedOver(Scope before) {
            if (before == null) return false;
            if (allBranches && !before.allBranches) return true;
            if (allSectors && !before.allSectors) return true;
            if (!allBranches && !before.allBranches && !before.branches.containsAll(branches)) return true;
            return !allSectors && !before.allSectors && !before.sectors.containsAll(sectors);
        }

        /** Whether the earlier scope reached something this one does not (the device then drops it). */
        public boolean lostFrom(Scope before) {
            return before != null && before.gainedOver(this);
        }
    }

    // ---- a transfer's receipt sent again

    /** A line of a receipt: the item by id or by the sender's code or tag, and the outcome sent. */
    public record Line(UUID itemId, String code, String outcome) {
    }

    /** An item of the transfer: its id, the sender's code and tag as printed, and its status now. */
    public record Held(UUID id, String code, String tagCode, String status) {
    }

    /** Whether every line's item already holds the outcome the line sends (the receipt got through before). */
    public static boolean allReceived(List<Line> lines, List<Held> items) {
        if (lines.isEmpty()) return false;
        for (Line l : lines) {
            Held match = null;
            for (Held i : items) {
                if (l.itemId() != null ? l.itemId().equals(i.id())
                        : l.code() != null && (l.code().trim().equalsIgnoreCase(String.valueOf(i.code()))
                        || l.code().trim().equalsIgnoreCase(String.valueOf(i.tagCode())))) {
                    match = i;
                    break;
                }
            }
            if (match == null || !l.outcome().equals(match.status())) return false;
        }
        return true;
    }

    // ---- codes from a device's block

    /**
     * The number of a code made from a block ({@code prefix} + the number padded to {@code width} + {@code suffix}),
     * or null when the code is not of that form.
     */
    public static Long blockNumber(String code, String prefix, String suffix, int width) {
        if (code == null) return null;
        String c = code.trim().toUpperCase(Locale.ROOT);
        if (!c.startsWith(prefix) || !c.endsWith(suffix) || c.length() < prefix.length() + suffix.length() + width) return null;
        String digits = c.substring(prefix.length(), c.length() - suffix.length());
        if (digits.isEmpty() || digits.length() > 18 || !digits.chars().allMatch(Character::isDigit)) return null;
        // exactly what the counter renders: padded to the width, no extra leading zeros beyond it
        long n = Long.parseLong(digits);
        String rendered = Long.toString(n);
        String padded = rendered.length() >= width ? rendered : "0".repeat(width - rendered.length()) + rendered;
        return padded.equals(digits) ? n : null;
    }

    /**
     * Whether a phone's position can be recorded: a latitude and a longitude in range, and an accuracy (when given) of 0
     * to 1000 metres. A fix worse than a kilometre says little of where an asset is.
     */
    static boolean usable(Double lat, Double lng, Double accuracy) {
        if (lat == null || lng == null || lat.isNaN() || lng.isNaN()) return false;
        if (lat < -90 || lat > 90 || lng < -180 || lng > 180) return false;
        return accuracy == null || !accuracy.isNaN() && accuracy >= 0 && accuracy <= 1000;
    }
}
