package com.pointregister.stocktake.application;

import com.pointregister.exception.ApiError;
import com.pointregister.stocktake.domain.Stocktake;
import com.pointregister.stocktake.domain.StocktakeLine;
import com.pointregister.stocktake.domain.StocktakeScan;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.pointregister.stocktake.domain.StocktakeLine.Resolution.*;
import static com.pointregister.stocktake.domain.StocktakeLine.Result.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

class StocktakeRulesTest {
    static final UUID ROOM_A = UUID.randomUUID();
    static final UUID ROOM_B = UUID.randomUUID();

    static String code(Executable e) {
        try {
            e.execute();
        } catch (ApiError error) {
            return error.getDetails();
        } catch (Throwable t) {
            fail(t);
        }
        return null;
    }

    @Test
    void whatAScanMeans() {
        // not expected here
        assertThat(StocktakeRules.outcome(null, null, ROOM_A)).isEqualTo(StocktakeScan.Outcome.UNEXPECTED);
        // where it should be, or ticked without a place
        assertThat(StocktakeRules.outcome(PENDING, ROOM_A, ROOM_A)).isEqualTo(StocktakeScan.Outcome.FOUND);
        assertThat(StocktakeRules.outcome(PENDING, ROOM_A, null)).isEqualTo(StocktakeScan.Outcome.FOUND);
        // elsewhere, or in a room when it had none
        assertThat(StocktakeRules.outcome(PENDING, ROOM_A, ROOM_B)).isEqualTo(StocktakeScan.Outcome.WRONG_LOCATION);
        assertThat(StocktakeRules.outcome(PENDING, null, ROOM_B)).isEqualTo(StocktakeScan.Outcome.WRONG_LOCATION);
        // counted already: nothing changes
        assertThat(StocktakeRules.outcome(FOUND, ROOM_A, ROOM_B)).isEqualTo(StocktakeScan.Outcome.REPEAT);
        assertThat(StocktakeRules.outcome(UNEXPECTED, null, ROOM_A)).isEqualTo(StocktakeScan.Outcome.REPEAT);
    }

    @Test
    void theLinesResultAfterAScan() {
        assertThat(StocktakeRules.resultOf(StocktakeScan.Outcome.FOUND, PENDING)).isEqualTo(FOUND);
        assertThat(StocktakeRules.resultOf(StocktakeScan.Outcome.WRONG_LOCATION, PENDING)).isEqualTo(WRONG_LOCATION);
        assertThat(StocktakeRules.resultOf(StocktakeScan.Outcome.UNEXPECTED, PENDING)).isEqualTo(UNEXPECTED);
        assertThat(StocktakeRules.resultOf(StocktakeScan.Outcome.REPEAT, WRONG_LOCATION)).isEqualTo(WRONG_LOCATION);
    }

    @Test
    void differencesAndFindsMustBeReconciled() {
        assertThat(StocktakeRules.needsReconciling(FOUND, false)).isFalse();
        assertThat(StocktakeRules.needsReconciling(FOUND, true)).isTrue();
        assertThat(StocktakeRules.needsReconciling(WRONG_LOCATION, false)).isTrue();
        assertThat(StocktakeRules.needsReconciling(UNEXPECTED, false)).isTrue();
        assertThat(StocktakeRules.needsReconciling(MISSING, false)).isTrue();
        assertThat(StocktakeRules.needsReconciling(PENDING, false)).isFalse();
    }

    @Test
    void resolutionsFitTheirLine() {
        assertThat(StocktakeRules.allowed(MISSING, false, true)).containsExactlyInAnyOrder(MARK_MISSING, IGNORE);
        // already recorded as missing: nothing to mark
        assertThat(StocktakeRules.allowed(MISSING, true, true)).containsExactly(IGNORE);
        assertThat(StocktakeRules.allowed(WRONG_LOCATION, false, true)).containsExactlyInAnyOrder(RELOCATE, IGNORE);
        assertThat(StocktakeRules.allowed(UNEXPECTED, false, true)).containsExactlyInAnyOrder(RELOCATE, IGNORE);
        // another branch's asset moves by a movement, not a stock-take
        assertThat(StocktakeRules.allowed(UNEXPECTED, false, false)).containsExactly(IGNORE);
        assertThat(StocktakeRules.allowed(FOUND, true, true)).containsExactlyInAnyOrder(MARK_FOUND, IGNORE);
        assertThat(StocktakeRules.allowed(PENDING, false, true)).isEmpty();

        StocktakeRules.requireResolution(MISSING, false, true, MARK_MISSING, null);
        assertThat(code(() -> StocktakeRules.requireResolution(MISSING, false, true, RELOCATE, null))).isEqualTo("RESOLUTION_NOT_ALLOWED");
        assertThat(code(() -> StocktakeRules.requireResolution(MISSING, false, true, null, null))).isEqualTo("RESOLUTION_NOT_ALLOWED");
        assertThat(code(() -> StocktakeRules.requireResolution(MISSING, false, true, IGNORE, null))).isEqualTo("NOTE_REQUIRED");
        StocktakeRules.requireResolution(MISSING, false, true, IGNORE, "On loan to the ministry");
    }

    @Test
    void statusesAndFields() {
        StocktakeRules.requireStatus(Stocktake.Status.DRAFT, Stocktake.Status.DRAFT);
        assertThat(code(() -> StocktakeRules.requireStatus(Stocktake.Status.CLOSED, Stocktake.Status.DRAFT, Stocktake.Status.COUNTING)))
                .isEqualTo("STOCKTAKE_WRONG_STATUS");
        assertThat(code(() -> StocktakeRules.name(" "))).isEqualTo("NAME_REQUIRED");
        assertThat(code(() -> StocktakeRules.name("x".repeat(121)))).isEqualTo("NAME_REQUIRED");
        assertThat(StocktakeRules.name(" Year end ")).isEqualTo("Year end");
        assertThat(code(() -> StocktakeRules.clientId(" "))).isEqualTo("CLIENT_ID_REQUIRED");
        assertThat(code(() -> StocktakeRules.clientId("x".repeat(65)))).isEqualTo("CLIENT_ID_REQUIRED");
        assertThat(StocktakeRules.note(" ")).isNull();
        assertThat(code(() -> StocktakeRules.note("x".repeat(1001)))).isEqualTo("NOTE_TOO_LONG");
        assertThat(StocktakeRules.number(2026, 7)).isEqualTo("ST-2026-00007");
    }

    @Test
    void countsListEveryResult() {
        Map<StocktakeLine.Result, Long> c = StocktakeRules.counts(List.of(FOUND, FOUND, MISSING));
        assertThat(c).containsEntry(FOUND, 2L).containsEntry(MISSING, 1L).containsEntry(UNEXPECTED, 0L).hasSize(5);
    }

    @Test
    void anUnknownCodeIsTakenOnChargeByTheAssetOfThatCodeOrTag() {
        assertThat(StocktakeRules.codeMatches(" old-tag-0042 ", "TKD-00031", "OLD-TAG-0042")).isTrue();
        assertThat(StocktakeRules.codeMatches("TKD-00031", "tkd-00031", null)).isTrue();
        assertThat(StocktakeRules.codeMatches("OLD-TAG-0042", "TKD-00031", null)).isFalse();
        assertThat(StocktakeRules.codeMatches(null, "TKD-00031", null)).isFalse();
    }
}
