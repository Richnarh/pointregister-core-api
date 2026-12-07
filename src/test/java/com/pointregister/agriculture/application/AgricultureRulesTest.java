package com.pointregister.agriculture.application;

import com.pointregister.agriculture.domain.Season;
import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Agriculture pack's rules: a season's steps and flags, yields, a machine's share of a window. No Spring, no database. */
class AgricultureRulesTest {
    final LocalDate today = LocalDate.of(2026, 12, 7);

    @Test
    void aSeasonMovesForwardOrIsAbandoned() {
        AgricultureRules.requireStep(Season.Status.PLANNED, Season.Status.PLANTED);
        AgricultureRules.requireStep(Season.Status.PLANTED, Season.Status.HARVESTED);
        AgricultureRules.requireStep(Season.Status.PLANTED, Season.Status.ABANDONED);
        assertThatThrownBy(() -> AgricultureRules.requireStep(Season.Status.PLANNED, Season.Status.HARVESTED)).isInstanceOf(ApiError.class)
                .hasMessageContaining("planned");
        assertThatThrownBy(() -> AgricultureRules.requireStep(Season.Status.HARVESTED, Season.Status.ABANDONED)).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> AgricultureRules.requireStep(Season.Status.PLANTED, Season.Status.PLANNED)).isInstanceOf(ApiError.class);
    }

    @Test
    void aSeasonsFlags() {
        assertThat(AgricultureRules.seasonFlags(Season.Status.PLANNED, today.minusDays(3), today.plusDays(100), false, today))
                .containsExactly(AgricultureRules.SeasonFlag.LATE_PLANTING);
        assertThat(AgricultureRules.seasonFlags(Season.Status.PLANTED, today.minusDays(90), today.plusDays(10), true, today))
                .containsExactlyInAnyOrder(AgricultureRules.SeasonFlag.HARVEST_DUE, AgricultureRules.SeasonFlag.TASK_OVERDUE);
        assertThat(AgricultureRules.seasonFlags(Season.Status.PLANTED, today.minusDays(120), today.minusDays(1), false, today))
                .containsExactly(AgricultureRules.SeasonFlag.HARVEST_OVERDUE);
        // harvested: nothing more to flag, overdue tasks or not
        assertThat(AgricultureRules.seasonFlags(Season.Status.HARVESTED, today.minusDays(120), today.minusDays(1), true, today)).isEmpty();
    }

    @Test
    void yieldsAndAMachinesShareOfTheWindow() {
        assertThat(AgricultureRules.perHectare(new BigDecimal("37.5"), new BigDecimal("15"))).isEqualByComparingTo("2.50");
        assertThat(AgricultureRules.perHectare(new BigDecimal("10"), null)).isNull();
        LocalDate from = LocalDate.of(2026, 11, 1), to = LocalDate.of(2026, 11, 30);
        // three days inside, two days hanging over the start, none outside
        assertThat(AgricultureRules.overlapDays(LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 12), from, to)).isEqualTo(3);
        assertThat(AgricultureRules.overlapDays(LocalDate.of(2026, 10, 30), LocalDate.of(2026, 11, 2), from, to)).isEqualTo(2);
        assertThat(AgricultureRules.overlapDays(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 3), from, to)).isZero();
        assertThat(AgricultureRules.percent(6, 30)).isEqualByComparingTo("20.0");
        assertThat(AgricultureRules.percent(1, 0)).isEqualByComparingTo("0");
    }
}
