package com.pointregister.publicsector.application;

import com.pointregister.exception.ApiError;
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
}
