package com.pointregister.publicsector.application;

import com.pointregister.exception.ApiError;
import com.pointregister.publicsector.domain.BoardSurveyItem.Cause;
import com.pointregister.publicsector.domain.BoardSurveyItem.Finding;
import com.pointregister.publicsector.domain.BoardSurveyItem.Recommendation;
import com.pointregister.publicsector.domain.EmbossingCheck.Result;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Public Sector pack's rules: embossing, GV plates, the board of survey. No Spring, no database. */
class PublicSectorRulesTest {
    final LocalDate today = LocalDate.of(2026, 12, 6);

    @Test
    void anEmbossedNumberMatchesWhateverItsSeparators() {
        assertThat(PublicSectorRules.result("HMA/FF/2021/014", "hma-ff-2021-014", null)).isEqualTo(Result.MATCH);
        assertThat(PublicSectorRules.result("HMA/IT/2022/003", "HMA/IT/2022/030", null)).isEqualTo(Result.MISMATCH);
        assertThat(PublicSectorRules.result("HMA/IT/2022/003", null, Result.ILLEGIBLE)).isEqualTo(Result.ILLEGIBLE);
        assertThatThrownBy(() -> PublicSectorRules.result("HMA/IT/2022/003", " ", null)).isInstanceOf(ApiError.class);
    }

    @Test
    void embossingStates() {
        assertThat(PublicSectorRules.embossing(null, null, null, today)).isEqualTo(PublicSectorRules.EmbossingState.NOT_EMBOSSED);
        assertThat(PublicSectorRules.embossing("X1", null, null, today)).isEqualTo(PublicSectorRules.EmbossingState.NEVER_CHECKED);
        assertThat(PublicSectorRules.embossing("X1", today, Result.MISMATCH, today)).isEqualTo(PublicSectorRules.EmbossingState.MISMATCH);
        assertThat(PublicSectorRules.embossing("X1", today.minusMonths(13), Result.MATCH, today)).isEqualTo(PublicSectorRules.EmbossingState.DUE);
        assertThat(PublicSectorRules.embossing("X1", today.minusMonths(11), Result.MATCH, today)).isEqualTo(PublicSectorRules.EmbossingState.OK);
    }

    @Test
    void gvPlatesAndVehicleFlags() {
        assertThat(PublicSectorRules.validPlate("GV 1234-20")).isTrue();
        assertThat(PublicSectorRules.validPlate("gv1234-20")).isTrue();
        assertThat(PublicSectorRules.validPlate("GR 1234-20")).isFalse();
        assertThat(PublicSectorRules.duplicates(List.of("GV 1234-20", "gv1234 20", "GV 77-21"))).containsExactly("GV123420");
        assertThat(PublicSectorRules.vehicle(null, today.minusDays(1), today.plusDays(9), true, false, today))
                .containsExactly(PublicSectorRules.VehicleFlag.NO_PLATE, PublicSectorRules.VehicleFlag.DUPLICATE_PLATE,
                        PublicSectorRules.VehicleFlag.INSURANCE_EXPIRED);
        assertThat(PublicSectorRules.vehicle("GR 1-20", null, today.minusDays(2), false, true, today))
                .containsExactly(PublicSectorRules.VehicleFlag.PLATE_INVALID, PublicSectorRules.VehicleFlag.DUPLICATE_CHASSIS,
                        PublicSectorRules.VehicleFlag.ROADWORTHY_EXPIRED);
    }

    @Test
    void theBoardsRecommendationFollowsItsFinding() {
        assertThat(PublicSectorRules.defaultFor(Finding.MISSING)).isEqualTo(Recommendation.WRITE_OFF);
        assertThat(PublicSectorRules.defaultFor(Finding.OBSOLETE)).isEqualTo(Recommendation.DISPOSE_SCRAP);
        PublicSectorRules.requireFits(Finding.UNSERVICEABLE, Recommendation.DISPOSE_AUCTION);
        assertThatThrownBy(() -> PublicSectorRules.requireFits(Finding.UNSERVICEABLE, Recommendation.KEEP)).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> PublicSectorRules.requireFits(Finding.MISSING, Recommendation.DISPOSE_SCRAP)).isInstanceOf(ApiError.class);
        assertThat(PublicSectorRules.disposalMethod(Recommendation.DISPOSE_AUCTION)).isEqualTo("AUCTION");
        assertThat(PublicSectorRules.disposalMethod(Recommendation.KEEP)).isNull();
        assertThat(PublicSectorRules.surveyNumber(2026, 3)).isEqualTo("BOS-2026-00003");
    }

    @Test
    void theBoardsMakeUp() {
        var m = PublicSectorRules.makeup("Chair A", List.of("Member B", "Engineer C"), "Engineer C", "Member B");
        assertThat(m.technicalMember()).isEqualTo("Engineer C");
        assertThat(m.departmentMember()).isEqualTo("Member B");
        assertCode(() -> PublicSectorRules.makeup("Chair A", List.of("Member B"), "Member B", null), "BOARD_TOO_SMALL");
        assertCode(() -> PublicSectorRules.makeup("Chair A", List.of("Member B", "Member D"), null, null), "TECHNICAL_MEMBER_REQUIRED");
        assertCode(() -> PublicSectorRules.makeup("Chair A", List.of("Member B", "Member D"), "Engineer C", null), "TECHNICAL_MEMBER_NOT_ON_BOARD");
        assertCode(() -> PublicSectorRules.makeup("Chair A", List.of("Member B", "Member D"), "Member D", "Someone E"),
                "DEPARTMENT_MEMBER_NOT_ON_BOARD");
    }

    @Test
    void aReportIsSubmittedWithItsCausesAndEstimates() {
        var ok = new PublicSectorRules.ItemFacts("A1", Finding.SERVICEABLE, Recommendation.KEEP, null, null);
        PublicSectorRules.requireSubmittable(List.of(ok));
        assertCode(() -> PublicSectorRules.requireSubmittable(List.of(new PublicSectorRules.ItemFacts("A2", null, null, null, null))), "FINDINGS_MISSING");
        assertCode(() -> PublicSectorRules.requireSubmittable(List.of(new PublicSectorRules.ItemFacts("A3", Finding.UNSERVICEABLE,
                Recommendation.DISPOSE_SCRAP, null, null))), "CAUSE_MISSING");
        assertCode(() -> PublicSectorRules.requireSubmittable(List.of(new PublicSectorRules.ItemFacts("A4", Finding.UNSERVICEABLE,
                Recommendation.DISPOSE_AUCTION, Cause.FAIR_WEAR_AND_TEAR, null))), "ESTIMATE_MISSING");
        assertThat(PublicSectorRules.reportPart(Finding.UNSERVICEABLE, Cause.FAIR_WEAR_AND_TEAR)).isEqualTo("Fair wear and tear");
        assertThat(PublicSectorRules.reportPart(Finding.MISSING, Cause.THEFT_OR_LOSS)).startsWith("Other causes");
    }

    @Test
    void cagdWords() {
        assertThat(PublicSectorRules.cagdStatus("IN_STORE", false)).isEqualTo("Not in use");
        assertThat(PublicSectorRules.cagdStatus("IN_USE", true)).isEqualTo("Work in progress");
        assertThat(PublicSectorRules.cagdStatus("UNDER_REPAIR", false)).isEqualTo("Undergoing service");
        assertThat(PublicSectorRules.cagdCondition("MISSING", "GOOD")).isEqualTo("Not sighted");
        assertThat(PublicSectorRules.cagdCondition("IN_USE", "POOR")).isEqualTo("Needs repairs");
        assertThat(PublicSectorRules.cagdCondition("IN_USE", "BROKEN")).isEqualTo("Unserviceable");
    }

    private static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiError.class, e -> assertThat(e.getDetails()).isEqualTo(code));
    }
}
