package com.pointregister.land.application;

import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Land pack's rules: boundaries and their area, a parcel's flags, due dates. No Spring, no database. */
class LandRulesTest {
    final LocalDate today = LocalDate.of(2026, 12, 6);
    /** A square of 0.001° a side near Accra: about 110 m by 110 m, three acres. */
    static final String SQUARE = "5.600000, -0.190000\n5.601000, -0.190000\n\n5.601000 -0.189000\n5.600000;-0.189000";

    @Test
    void aBoundaryIsReadOneCornerALine() {
        List<LandRules.Point> b = LandRules.boundary(SQUARE);
        assertThat(b).hasSize(4);
        assertThat(b.get(2).lng()).isEqualTo(-0.189);
        assertThatThrownBy(() -> LandRules.boundary("5.6, -0.19\nnorth of the river")).isInstanceOf(ApiError.class).hasMessageContaining("Line 2");
        assertThatThrownBy(() -> LandRules.boundary("95.0, 1.0")).isInstanceOf(ApiError.class);
        assertThat(LandRules.boundaryOrEmpty("rubbish")).isEmpty();
    }

    @Test
    void theAreaInsideABoundaryInAcres() {
        BigDecimal acres = LandRules.acres(LandRules.boundary(SQUARE));
        assertThat(acres.doubleValue()).isBetween(2.95, 3.10);
        assertThat(LandRules.acres(LandRules.boundary("5.6, -0.19\n5.601, -0.19"))).isNull();
    }

    @Test
    void aParcelsFlags() {
        LandRules.Parcel p = new LandRules.Parcel(LandRules.boundary(SQUARE), new BigDecimal("10"), today.plusDays(60), today.minusDays(1),
                today.plusDays(100), "Pending", today.plusDays(7), today.minusMonths(7), true);
        assertThat(LandRules.flags(p, today)).containsExactly(LandRules.Flag.AREA_MISMATCH, LandRules.Flag.LEASE_ENDING,
                LandRules.Flag.GROUND_RENT_OVERDUE, LandRules.Flag.IN_LITIGATION, LandRules.Flag.COURT_SOON, LandRules.Flag.ENCROACHED,
                LandRules.Flag.INSPECTION_DUE);
        LandRules.Parcel quiet = new LandRules.Parcel(LandRules.boundary(SQUARE), new BigDecimal("3"), null, null, null, "None", null, today, false);
        assertThat(LandRules.flags(quiet, today)).isEmpty();
        LandRules.Parcel bare = new LandRules.Parcel(List.of(), null, today.minusDays(1), null, null, null, null, null, false);
        assertThat(LandRules.flags(bare, today)).containsExactly(LandRules.Flag.NO_BOUNDARY, LandRules.Flag.LEASE_EXPIRED, LandRules.Flag.INSPECTION_DUE);
    }

    @Test
    void payingMovesTheDueDateOnAYear() {
        assertThat(LandRules.nextDue(LocalDate.of(2026, 3, 31), 2026, today)).isEqualTo(LocalDate.of(2027, 3, 31));
        // paying an earlier year leaves a later due date as it is
        assertThat(LandRules.nextDue(LocalDate.of(2027, 3, 31), 2025, today)).isEqualTo(LocalDate.of(2027, 3, 31));
        assertThat(LandRules.nextDue(null, 2026, today)).isEqualTo(today.plusYears(1));
        assertThat(LandRules.litigation("None", true)).isEqualTo("Pending");
        assertThat(LandRules.litigation("On appeal", true)).isEqualTo("On appeal");
        assertThat(LandRules.litigation("Judgment given", false)).isEqualTo("Judgment given");
    }
}
