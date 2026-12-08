package com.pointregister.movement.application;

import com.pointregister.movement.domain.Movement;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The overdue email text and the overview's pure parts (the printed documents: JasperPdfTest). */
class MovementDocumentsTest {

    @Test
    void overdueEmailsSayWhereTheAssetsAre() {
        UUID from = UUID.randomUUID(), to = UUID.randomUUID(), party = UUID.randomUUID();
        Movement m = new Movement();
        m.setType(Movement.Type.BRANCH_TO_BRANCH);
        m.setFromBranchId(from);
        m.setToBranchId(to);
        m.setExpectedOn(LocalDate.of(2026, 12, 2));
        Map<UUID, String> branches = Map.of(from, "Accra Head Office", to, "Tema Depot");
        assertThat(MovementOverdueJob.describe(m, 3, branches, Map.of()))
                .isEqualTo("3 assets in transit from Accra Head Office to Tema Depot, expected on 2 Dec 2026");
        Movement t = new Movement();
        t.setType(Movement.Type.THIRD_PARTY);
        t.setFromBranchId(from);
        t.setThirdPartyId(party);
        t.setExpectedOn(LocalDate.of(2026, 12, 2));
        assertThat(MovementOverdueJob.describe(t, 1, branches, Map.of(party, "Kofi Repairs")))
                .isEqualTo("1 asset with Kofi Repairs, due back at Accra Head Office on 2 Dec 2026");
    }

    @Test
    void theOverviewCountsWithinReachAndUnderTheBranch() {
        UUID org = UUID.randomUUID(), b = UUID.randomUUID();
        OffsetDateTime end = OffsetDateTime.of(2026, 12, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        MovementOverview.Scope s = MovementOverview.scope(org, List.of(b), List.of("EDUCATION"), "b1.b3", end);
        assertThat(s.from()).contains("m.organisation_id = :org").contains("(m.from_branch_id IN (:reach) OR m.to_branch_id IN (:reach))")
                .contains("sa.sector_code IN (:sectors)").contains("sb.path <@ CAST(:branchPath AS ltree)");
        assertThat(s.params()).containsEntry("end", end).containsEntry("branchPath", "b1.b3");
        // away: dispatched and not yet received, resolved or completed at the moment counted
        assertThat(s.away()).contains("i.dispatched_at < :end").contains("i.received_at >= :end").contains("m.completed_at >= :end");
        MovementOverview.Scope everything = MovementOverview.scope(org, null, null, null, end);
        assertThat(everything.from()).doesNotContain(":reach").doesNotContain(":sectors").doesNotContain(":branchPath");
        assertThat(MovementOverview.endOf(LocalDate.of(2026, 11, 30))).isEqualTo(end);
        assertThat(MovementOverview.inSubtree("b1.b3.b7", "b1.b3")).isTrue();
        assertThat(MovementOverview.inSubtree("b1.b30", "b1.b3")).isFalse();
    }

    @Test
    void asAtAPastDayTheExpectedDateIsTheOneBeforeLaterExtensions() {
        UUID org = UUID.randomUUID();
        OffsetDateTime end = OffsetDateTime.of(2026, 12, 4, 0, 0, 0, 0, ZoneOffset.UTC);
        // counting now, no extension can come after: the date now, without a lookup per item
        assertThat(MovementOverview.scope(org, null, null, null, end, false).expected()).isEqualTo("m.expected_on");
        assertThat(MovementOverview.scope(org, null, null, null, end, true).expected())
                .contains("xs.step = 'EXTENDED' AND xs.occurred_at >= :end").contains("xs.data -> 'from'").contains("to_jsonb(m.expected_on)");

        // a movement due 1 Dec, extended on 5 Dec to 20 Dec, as at 3 Dec: due 1 Dec and overdue then
        MovementService.MovementSummaryView now = new MovementService.MovementSummaryView(UUID.randomUUID(), "MV-1",
                Movement.Type.BRANCH_TO_BRANCH, Movement.Status.IN_TRANSIT, null, null, null, null, null, null, null, null, null,
                LocalDate.of(2026, 12, 20), false, 7, null, "GHS", 1, 0, null, null, 3, null, null, Map.of());
        MovementService.MovementSummaryView then = now.dueAsAt(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 3));
        assertThat(then.expectedOn()).isEqualTo(LocalDate.of(2026, 12, 1));
        assertThat(then.overdue()).isTrue();
        assertThat(then.number()).isEqualTo("MV-1");
        assertThat(now.dueAsAt(null, LocalDate.of(2026, 12, 3)).overdue()).isFalse();
    }
}
