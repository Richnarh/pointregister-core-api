package com.pointregister.movement.application;

import com.pointregister.movement.domain.Movement;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class MovementListSqlTest {
    final UUID org = UUID.randomUUID();
    final LocalDate today = LocalDate.of(2026, 11, 30);

    MovementListSql.Context all() {
        return new MovementListSql.Context(org, null, null, null, null, today);
    }

    @Test
    void byDefaultOpenMovementsOfTheOrganisationNewestFirst() {
        MovementListSql.Query q = MovementListSql.build(MovementFilter.none(), all(), null, false);
        assertThat(q.sql()).contains("m.organisation_id = :org").contains("m.status NOT IN ('COMPLETED', 'CANCELLED')")
                .endsWith("ORDER BY m.requested_at DESC, m.id DESC");
        assertThat(q.params()).containsOnlyKeys("org");
    }

    @Test
    void changedSinceListsClosedMovementsTooInChangeOrderWithinReach() {
        UUID b = UUID.randomUUID();
        var since = java.time.Instant.parse("2026-11-01T00:00:00Z");
        var after = new com.pointregister.factory.SyncCursor(since.plusSeconds(60), UUID.randomUUID());
        MovementListSql.Query q = MovementListSql.build(MovementFilter.none(),
                new MovementListSql.Context(org, List.of(b), List.of("EDUCATION"), null, null, today), "number", true,
                new com.pointregister.factory.SyncCursor.Window(since, after));
        assertThat(q.sql()).doesNotContain("NOT IN ('COMPLETED', 'CANCELLED')")
                .contains("(m.from_branch_id IN (:reach) OR m.to_branch_id IN (:reach))")
                .contains("sa.sector_code IN (:sectors)")
                .contains("coalesce(m.updated_at, m.created_at) >= :syncSince")
                .contains("m.id > :syncId")
                .endsWith("ORDER BY coalesce(m.updated_at, m.created_at) ASC, m.id ASC");
        assertThat(q.params()).containsKeys("org", "reach", "sectors", "syncSince", "syncAt", "syncId");

        MovementFilter completed = new MovementFilter(null, List.of(Movement.Status.COMPLETED), null, null, null, null, null,
                null, null, null, null, null, null, null, null);
        assertThat(MovementListSql.build(completed, all(), null, false, new com.pointregister.factory.SyncCursor.Window(since, null)).sql())
                .contains("m.status IN (:statuses)");
    }

    @Test
    void aMovementIsSeenFromEitherEndAndNothingWhenNoBranchIsReached() {
        UUID b = UUID.randomUUID();
        MovementListSql.Query q = MovementListSql.build(MovementFilter.none(),
                new MovementListSql.Context(org, List.of(b), null, null, null, today), null, false);
        assertThat(q.sql()).contains("(m.from_branch_id IN (:reach) OR m.to_branch_id IN (:reach))");
        assertThat(q.params().get("reach")).isEqualTo(List.of(b));
        MovementListSql.Query none = MovementListSql.build(MovementFilter.none(),
                new MovementListSql.Context(org, List.of(), null, null, null, today), null, false);
        assertThat(none.params().get("reach")).isEqualTo(List.of(new UUID(0, 0)));
    }

    @Test
    void aMemberLimitedToSomeSectorsSeesMovementsCarryingTheirAssets() {
        MovementListSql.Query q = MovementListSql.build(MovementFilter.none(),
                new MovementListSql.Context(org, null, List.of("EDUCATION"), null, null, today), null, false);
        assertThat(q.sql()).contains("sa.sector_code IN (:sectors)");
        assertThat(q.params().get("sectors")).isEqualTo(List.of("EDUCATION"));
    }

    @Test
    void aChosenSectorKeepsTheMovementsCarryingItsAssets() {
        // the service narrows the sectors in reach to the chosen one: the same clause as a sector-limited member's
        MovementListSql.Query q = MovementListSql.build(new MovementFilter(null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, "EDUCATION"), new MovementListSql.Context(org, null, List.of("EDUCATION"), null, null, today), null, false);
        assertThat(q.sql()).contains("sa.sector_code IN (:sectors)");
        assertThat(q.params().get("sectors")).isEqualTo(List.of("EDUCATION"));
        assertThat(MovementFilter.none().sector()).isNull();
    }

    @Test
    void theBranchTabsPickTheEnd() {
        MovementFilter out = new MovementFilter(null, null, null, UUID.randomUUID(), MovementFilter.Direction.OUTGOING,
                null, null, null, null, null, null, null, null, null);
        MovementListSql.Context ctx = new MovementListSql.Context(org, null, null, "b1.b2", null, today);
        String outgoing = MovementListSql.build(out, ctx, null, false).sql();
        assertThat(outgoing).contains("fb.id = m.from_branch_id").doesNotContain("tb.id = m.to_branch_id");
        MovementFilter in = new MovementFilter(null, null, null, UUID.randomUUID(), MovementFilter.Direction.INCOMING,
                null, null, null, null, null, null, null, null, null);
        assertThat(MovementListSql.build(in, ctx, null, false).sql()).contains("tb.id = m.to_branch_id").doesNotContain("fb.id");
        MovementFilter either = new MovementFilter(null, null, null, UUID.randomUUID(), null,
                null, null, null, null, null, null, null, null, null);
        assertThat(MovementListSql.build(either, ctx, null, false).sql()).contains("fb.id").contains("tb.id").contains(" OR ");
    }

    @Test
    void everyFilterIsAParameter() {
        UUID party = UUID.randomUUID();
        MovementFilter f = new MovementFilter(List.of(Movement.Type.THIRD_PARTY), List.of(Movement.Status.WITH_THIRD_PARTY), null,
                null, null, party, true, true, LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30),
                new BigDecimal("100"), new BigDecimal("5000"), null, "MV-2026");
        MovementListSql.Query q = MovementListSql.build(f, new MovementListSql.Context(org, null, null, null, "c1.c4", today),
                "expectedOn", false);
        assertThat(q.params()).containsKeys("types", "statuses", "thirdParty", "today", "requestedFrom", "requestedTo",
                "valueMin", "valueMax", "categoryPath", "q");
        assertThat(q.params().get("types")).isEqualTo(List.of("THIRD_PARTY"));
        assertThat(q.params().get("q")).isEqualTo("%MV-2026%");
        // explicit statuses replace the open-only default
        assertThat(q.sql()).doesNotContain("NOT IN ('COMPLETED'").contains("m.expected_on < :today")
                .contains("xi.difference IS NOT NULL").endsWith("ORDER BY m.expected_on ASC NULLS LAST, m.id ASC");
    }

    @Test
    void includeClosedListsEverything() {
        MovementFilter f = new MovementFilter(null, null, true, null, null, null, null, null, null, null, null, null, null, null);
        assertThat(MovementListSql.build(f, all(), null, false).sql()).doesNotContain("COMPLETED");
    }

    @Test
    void nothingTheClientSendsIsWrittenIntoTheSql() {
        String nasty = "x' OR '1'='1 -- %_\\";
        MovementFilter f = new MovementFilter(null, null, null, null, null, null, null, null, null, null, null, null, null, nasty);
        MovementListSql.Query q = MovementListSql.build(f, all(), "requestedAt; DROP TABLE movement", true);
        assertThat(q.sql()).doesNotContain(nasty).doesNotContain("DROP");
        assertThat(q.params().get("q")).isEqualTo("%x' OR '1'='1 -- \\%\\_\\\\%");
        // an unknown sort falls back to the default
        assertThat(q.sql()).endsWith("ORDER BY m.requested_at DESC, m.id DESC");
    }

    @Test
    void emptyEntriesInListsAreIgnored() {
        List<Movement.Status> onlyNull = new ArrayList<>();
        onlyNull.add(null);
        MovementFilter f = new MovementFilter(null, onlyNull, null, null, null, null, null, null, null, null, null, null, null, null);
        MovementListSql.Query q = MovementListSql.build(f, all(), null, false);
        assertThat(q.sql()).doesNotContain("m.status IN").contains("NOT IN ('COMPLETED', 'CANCELLED')");
    }
}
