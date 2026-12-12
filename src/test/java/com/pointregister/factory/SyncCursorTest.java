package com.pointregister.factory;

import com.pointregister.exception.ApiError;
import com.pointregister.records.PagedResult;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SyncCursorTest {

    private static final Instant T = Instant.parse("2026-03-01T10:15:30.123456Z");

    @Test
    void roundTrip() {
        SyncCursor c = new SyncCursor(T, UUID.fromString("0190a3b2-7c4d-7e8f-9a0b-1c2d3e4f5a6b"));
        String encoded = c.encode();
        assertThat(encoded).matches("[A-Za-z0-9_-]+");
        assertThat(SyncCursor.decode(encoded)).isEqualTo(c);
    }

    @Test
    void roundTripKeepsMicrosecondsAndConvertsOffsetsToUtc() {
        OffsetDateTime at = OffsetDateTime.of(2026, 3, 1, 11, 15, 30, 123_456_000, ZoneOffset.ofHours(1));
        SyncCursor c = SyncCursor.of(at, UUID.randomUUID());
        assertThat(SyncCursor.decode(c.encode()).at()).isEqualTo(T);
    }

    @Test
    void malformedCursorsAre400CursorInvalid() {
        for (String bad : List.of("", "   ", "not base64!", "%%%", b64("no-separator"), b64("2026-03-01T10:15:30Z|"),
                b64("yesterday|0190a3b2-7c4d-7e8f-9a0b-1c2d3e4f5a6b"), b64("2026-03-01T10:15:30Z|not-a-uuid"),
                b64("2026-03-01T10:15:30Z|1-1-1-1-1"), b64("2026-03-01T10:15:30Z|a|0190a3b2-7c4d-7e8f-9a0b-1c2d3e4f5a6b"),
                "x".repeat(500))) {
            assertThatThrownBy(() -> SyncCursor.decode(bad))
                    .as(bad)
                    .isInstanceOfSatisfying(ApiError.class, e -> {
                        assertThat(e.getStatus().value()).isEqualTo(400);
                        assertThat(e.getDetails()).isEqualTo("CURSOR_INVALID");
                    });
        }
        assertThatThrownBy(() -> SyncCursor.decode(null)).isInstanceOf(ApiError.class);
    }

    @Test
    void windowIsNullWithoutUpdatedSince() {
        assertThat(SyncCursor.Window.of(null, null)).isNull();
        assertThat(SyncCursor.Window.of(null, " ")).isNull();
    }

    @Test
    void cursorWithoutUpdatedSinceIs400() {
        String cursor = new SyncCursor(T, UUID.randomUUID()).encode();
        assertThatThrownBy(() -> SyncCursor.Window.of(null, cursor))
                .isInstanceOfSatisfying(ApiError.class, e -> {
                    assertThat(e.getStatus().value()).isEqualTo(400);
                    assertThat(e.getDetails()).isEqualTo("UPDATED_SINCE_REQUIRED");
                });
    }

    @Test
    void windowReadsUpdatedSinceAndCursor() {
        SyncCursor after = new SyncCursor(T, UUID.randomUUID());
        SyncCursor.Window first = SyncCursor.Window.of(T.atOffset(ZoneOffset.UTC), null);
        assertThat(first.since()).isEqualTo(T);
        assertThat(first.after()).isNull();
        assertThat(first.params()).containsOnlyKeys("syncSince", "syncUntil");
        assertThat(first.sqlCondition("w")).isEqualTo(" AND coalesce(w.updated_at, w.created_at) >= :syncSince"
                + " AND coalesce(w.updated_at, w.created_at) < :syncUntil");

        SyncCursor.Window next = SyncCursor.Window.of(T.atOffset(ZoneOffset.UTC), after.encode());
        assertThat(next.after()).isEqualTo(after);
        assertThat(next.params()).containsOnlyKeys("syncSince", "syncUntil", "syncAt", "syncId");
        // a range start for the index, then the tie-break
        assertThat(next.sqlCondition("w")).contains("coalesce(w.updated_at, w.created_at) >= :syncAt AND");
        assertThat(next.jpqlCondition("e")).contains("e.id > :syncId").contains("coalesce(e.updatedAt, e.createdAt) > :syncAt");
        assertThatThrownBy(() -> SyncCursor.Window.of(T.atOffset(ZoneOffset.UTC), "garbage!"))
                .isInstanceOfSatisfying(ApiError.class, e -> assertThat(e.getDetails()).isEqualTo("CURSOR_INVALID"));
    }

    @Test
    void changedAtFallsBackToCreatedAt() {
        OffsetDateTime created = T.atOffset(ZoneOffset.UTC);
        OffsetDateTime updated = created.plusMinutes(5);
        assertThat(SyncCursor.changedAt(null, created)).isEqualTo(created);
        assertThat(SyncCursor.changedAt(updated, created)).isEqualTo(updated);
    }

    @Test
    void uuidsCompareUnsignedAsPostgresDoes() {
        UUID low = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID high = UUID.fromString("ffffffff-0000-0000-0000-000000000000");   // negative most significant bits
        assertThat(low.compareTo(high)).isPositive();                            // Java's signed order
        assertThat(SyncCursor.compareUuids(low, high)).isNegative();             // PostgreSQL's order
        UUID lsbLow = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID lsbHigh = UUID.fromString("00000000-0000-0000-8000-000000000000");
        assertThat(SyncCursor.compareUuids(lsbLow, lsbHigh)).isNegative();
        assertThat(SyncCursor.compareUuids(low, low)).isZero();
    }

    @Test
    void windowAdmitsRowsAtOrAfterSinceAndAfterTheCursorWithTiesById() {
        UUID a = UUID.fromString("00000000-0000-0000-0000-00000000000a");
        UUID b = UUID.fromString("00000000-0000-0000-0000-00000000000b");
        SyncCursor.Window first = new SyncCursor.Window(T, null);
        assertThat(first.admits(T, a)).isTrue();                     // at since: included
        assertThat(first.admits(T.minusNanos(1000), a)).isFalse();   // before since: out

        SyncCursor.Window next = new SyncCursor.Window(T, new SyncCursor(T, a));
        assertThat(next.admits(T, a)).isFalse();                     // the cursor's own row: already served
        assertThat(next.admits(T, b)).isTrue();                      // same time, later id
        assertThat(next.admits(T.plusNanos(1000), a)).isTrue();      // later time, any id
    }

    @Test
    void pageTrimsTheExtraRowAndPointsAtTheLastServed() {
        List<SyncCursor> rows = List.of(key(1, 1), key(1, 2), key(2, 1));
        SyncCursor.Page<SyncCursor> more = SyncCursor.Page.of(rows, 2, k -> k);
        assertThat(more.items()).containsExactly(key(1, 1), key(1, 2));
        assertThat(SyncCursor.decode(more.nextCursor())).isEqualTo(key(1, 2));

        SyncCursor.Page<SyncCursor> last = SyncCursor.Page.of(rows, 3, k -> k);
        assertThat(last.items()).hasSize(3);
        assertThat(last.nextCursor()).isNull();
        assertThat(SyncCursor.Page.of(List.<SyncCursor>of(), 5, k -> k).nextCursor()).isNull();
    }

    /** Paging a set with many ties on the time, as the database would: every row exactly once, in (time, id) order. */
    @Test
    void pagingServesEveryRowExactlyOnce() {
        List<SyncCursor> table = new ArrayList<>();
        java.util.Random random = new java.util.Random(7);
        for (int i = 0; i < 237; i++) {
            table.add(new SyncCursor(T.plusSeconds(random.nextInt(20) - 5), new UUID(random.nextLong(), random.nextLong())));
        }
        SyncCursor.Window window = new SyncCursor.Window(T, null);
        List<SyncCursor> expected = table.stream().filter(k -> window.admits(k.at(), k.id())).sorted(SyncCursor.ORDER).toList();

        List<SyncCursor> served = new ArrayList<>();
        String cursor = null;
        int pages = 0;
        do {
            SyncCursor.Window w = SyncCursor.Window.of(T.atOffset(ZoneOffset.UTC), cursor);
            List<SyncCursor> fetched = table.stream().filter(k -> w.admits(k.at(), k.id())).sorted(SyncCursor.ORDER).limit(11).toList();
            SyncCursor.Page<SyncCursor> page = SyncCursor.Page.of(fetched, 10, k -> k);
            served.addAll(page.items());
            cursor = page.nextCursor();
            pages++;
        } while (cursor != null && pages < 100);

        assertThat(cursor).isNull();
        assertThat(served).containsExactlyElementsOf(expected);
        Set<SyncCursor> unique = new HashSet<>(served);
        assertThat(unique).hasSize(served.size());
    }

    @Test
    void syncResultShape() {
        SyncCursor.Page<String> slice = new SyncCursor.Page<>(List.of("a", "b"), "next");
        PagedResult<String> page = Pagination.syncResult(slice, 2);
        assertThat(page.pageResult()).containsExactly("a", "b");
        assertThat(page.page()).isZero();
        assertThat(page.pageSize()).isEqualTo(2);
        // this page only: no count of the rest
        assertThat(page.count()).isEqualTo(2);
        assertThat(page.totalPages()).isEqualTo(1);
        assertThat(page.nextCursor()).isEqualTo("next");
        // the other paged lists keep their shape, without a cursor, and mapping keeps it
        assertThat(new PagedResult<>(List.of(1), 0, 25, 1, 1).nextCursor()).isNull();
        assertThat(Pagination.withContent(page, List.of(1, 2)).nextCursor()).isEqualTo("next");
    }

    @Test
    void theNewestSecondsWaitForTheNextPull() {
        java.time.Instant until = T.plusSeconds(100);
        SyncCursor.Window w = new SyncCursor.Window(T, null, until);
        assertThat(w.admits(T.plusSeconds(99), new UUID(0, 1))).isTrue();
        assertThat(w.admits(until, new UUID(0, 1))).isFalse();
        // the default end is now minus the settle time
        SyncCursor.Window now = new SyncCursor.Window(T, null);
        assertThat(now.until()).isBefore(java.time.Instant.now().minus(SyncCursor.Window.SETTLE).plusSeconds(1));
    }

    private static SyncCursor key(int second, int id) {
        return new SyncCursor(T.plusSeconds(second), new UUID(0, id));
    }

    private static String b64(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }
}
