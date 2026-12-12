package com.pointregister.factory;

import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/**
 * The position in a "changed since" list ({@code ?updatedSince=}): the last row's change time and id. Such a list is
 * ordered by (change time, id) ascending, where the change time is {@code coalesce(updated_at, created_at)} (a row
 * written by native SQL may have no {@code updated_at}); the next page starts after the row this cursor names, so
 * rows sharing a time are split by id and none is served twice or skipped.
 * <p>
 * On the wire it is opaque: URL-safe base64 (no padding) of {@code <ISO instant>|<uuid>}.
 */
public record SyncCursor(Instant at, UUID id) {

    /** The "changed since" parameters, for the {@code @Operation} summaries of the lists that take them. */
    public static final String DOC = "Changed since (?updatedSince=2026-01-31T00:00:00Z&cursor=&size=): only the rows created or "
            + "updated at or after updatedSince (ISO-8601 date-time), closed, cancelled and disposed ones included with their final "
            + "status, oldest change first (ties by id), paged by cursor: send back data.nextCursor as cursor (null on the "
            + "last page); page and sort are not read; count is the rows on this page. Changes of the last few seconds wait for the "
            + "next pull (a change commits after its time is stamped); pull again from your last updatedSince minus a minute "
            + "and keep each id's latest. 400 CURSOR_INVALID, "
            + "UPDATED_SINCE_REQUIRED (cursor without updatedSince)";

    /** The change time of a row, as SQL: {@code coalesce(<alias>.updated_at, <alias>.created_at)}. */
    public static String sqlTime(String alias) {
        return "coalesce(" + alias + ".updated_at, " + alias + ".created_at)";
    }

    /** The change time of an entity, as JPQL. */
    public static String jpqlTime(String alias) {
        return "coalesce(" + alias + ".updatedAt, " + alias + ".createdAt)";
    }

    /**
     * Rows ordered as the database orders them: by time, then by id compared as PostgreSQL compares {@code uuid}
     * (unsigned, byte by byte), which is not {@link UUID#compareTo} (signed).
     */
    public static final Comparator<SyncCursor> ORDER = Comparator.comparing(SyncCursor::at)
            .thenComparing(SyncCursor::id, SyncCursor::compareUuids);

    public SyncCursor {
        if (at == null || id == null) throw new IllegalArgumentException("A cursor needs a time and an id");
    }

    public static SyncCursor of(OffsetDateTime at, UUID id) {
        return new SyncCursor(at.toInstant(), id);
    }

    /** {@code coalesce(updatedAt, createdAt)} of a row with those values. */
    public static OffsetDateTime changedAt(OffsetDateTime updatedAt, OffsetDateTime createdAt) {
        return updatedAt != null ? updatedAt : createdAt;
    }

    public String encode() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString((at + "|" + id).getBytes(StandardCharsets.UTF_8));
    }

    /** The cursor a client sent back; 400 {@code CURSOR_INVALID} when it is not one this API wrote. */
    public static SyncCursor decode(String encoded) {
        if (encoded == null || encoded.isBlank() || encoded.length() > 200) throw invalid();
        try {
            String text = new String(Base64.getUrlDecoder().decode(encoded.strip()), StandardCharsets.UTF_8);
            int bar = text.indexOf('|');
            if (bar < 0 || bar != text.lastIndexOf('|')) throw invalid();
            Instant at = Instant.parse(text.substring(0, bar));
            String id = text.substring(bar + 1);
            // UUID.fromString accepts short forms such as "1-1-1-1-1"; only the canonical 36 characters are ours
            if (id.length() != 36) throw invalid();
            return new SyncCursor(at, UUID.fromString(id));
        } catch (IllegalArgumentException | DateTimeException e) {
            throw invalid();
        }
    }

    /** True when the row at ({@code at}, {@code id}) comes after this cursor, i.e. belongs on a later page. */
    public boolean isBefore(Instant at, UUID id) {
        return ORDER.compare(this, new SyncCursor(at, id)) < 0;
    }

    /** PostgreSQL's {@code uuid} order: the 16 bytes compared unsigned. */
    public static int compareUuids(UUID a, UUID b) {
        int high = Long.compareUnsigned(a.getMostSignificantBits(), b.getMostSignificantBits());
        return high != 0 ? high : Long.compareUnsigned(a.getLeastSignificantBits(), b.getLeastSignificantBits());
    }

    private static ApiError invalid() {
        return new ApiError(HttpStatus.BAD_REQUEST, "The cursor is not valid: send back the nextCursor of the previous page.",
                "CURSOR_INVALID");
    }

    /**
     * A "changed since" request: rows changed at or after {@code since}, after the {@code after} cursor (null on the
     * first page).
     */
    public record Window(Instant since, SyncCursor after, Instant until) {

        /**
         * How long a change may wait between being stamped and being committed: rows newer than now minus this are
         * left to the next pull, so a cursor never passes a change that is not yet visible.
         */
        public static final java.time.Duration SETTLE = java.time.Duration.ofSeconds(5);

        public Window {
            if (since == null || until == null) throw new IllegalArgumentException("since and until are required");
        }

        /** Up to now minus {@link #SETTLE}. */
        public Window(Instant since, SyncCursor after) {
            this(since, after, com.pointregister.utils.AppTime.now().toInstant().minus(SETTLE));
        }

        /**
         * The window of a list request, or null when {@code updatedSince} is not sent (the list's normal paging).
         * 400 {@code UPDATED_SINCE_REQUIRED} for a cursor without {@code updatedSince}; 400 {@code CURSOR_INVALID}
         * for a malformed cursor.
         */
        public static Window of(OffsetDateTime updatedSince, String cursor) {
            boolean hasCursor = cursor != null && !cursor.isBlank();
            if (updatedSince == null) {
                if (hasCursor) {
                    throw new ApiError(HttpStatus.BAD_REQUEST, "A cursor is only read with updatedSince: send the same updatedSince "
                            + "as the first page.", "UPDATED_SINCE_REQUIRED");
                }
                return null;
            }
            return new Window(updatedSince.toInstant(), hasCursor ? decode(cursor) : null);
        }

        /** True when a row changed at {@code at} with that {@code id} belongs to this window (from the cursor on). */
        public boolean admits(Instant at, UUID id) {
            return !at.isBefore(since) && at.isBefore(until) && (after == null || after.isBefore(at, id));
        }

        /**
         * The SQL condition for rows of {@code alias} in this window (starting with {@code AND}), and its parameters
         * in {@link #params()}.
         */
        public String sqlCondition(String alias) {
            String time = sqlTime(alias);
            String condition = " AND " + time + " >= :syncSince AND " + time + " < :syncUntil";
            if (after != null) {
                // the plain ">= :syncAt" gives the index a range start, so a page does not rescan from since
                condition += " AND " + time + " >= :syncAt AND (" + time + " > :syncAt OR " + alias + ".id > :syncId)";
            }
            return condition;
        }

        /** The JPQL condition for entities of {@code alias} in this window (no leading {@code AND}); see {@link #params()}. */
        public String jpqlCondition(String alias) {
            String time = jpqlTime(alias);
            String condition = time + " >= :syncSince AND " + time + " < :syncUntil";
            if (after != null) {
                condition += " AND " + time + " >= :syncAt AND (" + time + " > :syncAt OR " + alias + ".id > :syncId)";
            }
            return condition;
        }

        public static String sqlOrder(String alias) {
            return " ORDER BY " + sqlTime(alias) + " ASC, " + alias + ".id ASC";
        }

        public static String jpqlOrder(String alias) {
            return jpqlTime(alias) + " ASC, " + alias + ".id ASC";
        }

        /** The parameters of the conditions: the times as {@link OffsetDateTime} in UTC. */
        public Map<String, Object> params() {
            OffsetDateTime sinceAt = since.atOffset(ZoneOffset.UTC);
            OffsetDateTime untilAt = until.atOffset(ZoneOffset.UTC);
            if (after == null) return Map.of("syncSince", sinceAt, "syncUntil", untilAt);
            return Map.of("syncSince", sinceAt, "syncUntil", untilAt, "syncAt", after.at().atOffset(ZoneOffset.UTC), "syncId", after.id());
        }
    }

    /**
     * A page of a window from rows fetched in order with one extra ({@code size + 1} at most): the first {@code size}
     * rows, and the cursor of the last of them when the extra row shows that more follow (null on the last page).
     */
    public record Page<R>(List<R> items, String nextCursor) {

        public static <R> Page<R> of(List<R> fetched, int size, Function<R, SyncCursor> keyOf) {
            if (size < 1) throw new IllegalArgumentException("size must be positive");
            if (fetched.size() <= size) return new Page<>(List.copyOf(fetched), null);
            List<R> items = List.copyOf(fetched.subList(0, size));
            return new Page<>(items, keyOf.apply(items.getLast()).encode());
        }
    }
}
