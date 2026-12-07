package com.pointregister.telecom.application;

import com.pointregister.exception.ApiError;
import com.pointregister.telecom.application.TelecomRules.CpeState;
import com.pointregister.telecom.application.TelecomRules.Face;
import com.pointregister.telecom.application.TelecomRules.Slot;
import com.pointregister.telecom.application.TelecomRules.SupportState;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Telecom pack's rules: rack positions, customer equipment states, vendor support. No Spring, no database. */
class TelecomRulesTest {
    final LocalDate today = LocalDate.of(2026, 12, 7);
    final UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();

    @Test
    void heightsAreWholeUnitsInRange() {
        assertThat(TelecomRules.units("42")).isEqualTo(42);
        assertThat(TelecomRules.units(" 2.0 ")).isEqualTo(2);
        assertThat(TelecomRules.units("1.5")).isNull();
        assertThat(TelecomRules.units("0")).isNull();
        assertThat(TelecomRules.units("61")).isNull();
        assertThat(TelecomRules.units("tall")).isNull();
        assertThat(TelecomRules.units(null)).isNull();
    }

    @Test
    void anItemMustFitInsideTheRack() {
        TelecomRules.requireFits(1, 42, 42);
        TelecomRules.requireFits(41, 2, 42);
        assertThatThrownBy(() -> TelecomRules.requireFits(42, 2, 42)).isInstanceOf(ApiError.class).hasMessageContaining("U1 to U42");
        assertThatThrownBy(() -> TelecomRules.requireFits(0, 1, 42)).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> TelecomRules.requireFits(1, 0, 42)).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> TelecomRules.requireFits(1, 61, 60)).isInstanceOf(ApiError.class);
    }

    @Test
    void frontAndRearShareUnitsButFullDepthTakesBoth() {
        assertThat(TelecomRules.collide(Face.FRONT, Face.REAR)).isFalse();
        assertThat(TelecomRules.collide(Face.FRONT, Face.FRONT)).isTrue();
        assertThat(TelecomRules.collide(Face.FULL, Face.REAR)).isTrue();
        assertThat(TelecomRules.collide(Face.REAR, Face.FULL)).isTrue();
    }

    @Test
    void overlapsFindOnlyCollidingUnitsAndLeaveTheMovedItemOut() {
        List<Slot> rack = List.of(new Slot(a, 1, 2, Face.FULL), new Slot(b, 10, 1, Face.FRONT), new Slot(c, 10, 1, Face.REAR));
        assertThat(TelecomRules.overlaps(rack, 3, 7, Face.FRONT, null)).isEmpty();
        assertThat(TelecomRules.overlaps(rack, 2, 1, Face.REAR, null)).extracting(Slot::id).containsExactly(a);
        assertThat(TelecomRules.overlaps(rack, 9, 2, Face.FRONT, null)).extracting(Slot::id).containsExactly(b);
        assertThat(TelecomRules.overlaps(rack, 10, 1, Face.FULL, null)).extracting(Slot::id).containsExactly(b, c);
        // moving b up one unit does not clash with itself
        assertThat(TelecomRules.overlaps(rack, 10, 2, Face.FRONT, b)).isEmpty();
    }

    @Test
    void freeRunsAndFullnessCountEachFace() {
        List<Slot> rack = List.of(new Slot(a, 1, 2, Face.FULL), new Slot(b, 5, 3, Face.FRONT));
        assertThat(TelecomRules.freeRuns(rack, Face.FRONT, 10)).containsExactly(new int[]{3, 4}, new int[]{8, 10});
        assertThat(TelecomRules.freeRuns(rack, Face.REAR, 10)).containsExactly(new int[]{3, 10});
        assertThat(TelecomRules.used(rack, Face.FRONT, 10)).isEqualTo(5);
        assertThat(TelecomRules.used(rack, Face.REAR, 10)).isEqualTo(2);
        assertThat(TelecomRules.percentFull(rack, 10)).isEqualByComparingTo("50.0");
        assertThat(TelecomRules.percentFull(List.of(), 42)).isEqualByComparingTo("0");
        assertThat(TelecomRules.freeRuns(List.of(), Face.FRONT, 42)).containsExactly(new int[]{1, 42});
        // an item recorded past a lowered rack height is counted only within it
        assertThat(TelecomRules.used(List.of(new Slot(a, 40, 4, Face.FRONT)), Face.FRONT, 41)).isEqualTo(2);
    }

    @Test
    void customerEquipmentStatesFollowTheContractAndTheRecovery() {
        assertThat(TelecomRules.cpeState("INSTALLED", null, null, today)).isEqualTo(CpeState.INSTALLED);
        assertThat(TelecomRules.cpeState("INSTALLED", today.plusDays(31), null, today)).isEqualTo(CpeState.INSTALLED);
        assertThat(TelecomRules.cpeState("INSTALLED", today.plusDays(30), null, today)).isEqualTo(CpeState.ENDING);
        assertThat(TelecomRules.cpeState("INSTALLED", today, null, today)).isEqualTo(CpeState.ENDING);
        assertThat(TelecomRules.cpeState("INSTALLED", today.minusDays(1), null, today)).isEqualTo(CpeState.TO_RECOVER);
        assertThat(TelecomRules.cpeState("INSTALLED", today.minusDays(30), null, today)).isEqualTo(CpeState.TO_RECOVER);
        assertThat(TelecomRules.cpeState("INSTALLED", today.minusDays(31), null, today)).isEqualTo(CpeState.OVERDUE);
        // a recovery asked for runs to its own due date
        assertThat(TelecomRules.cpeState("RECOVERY_DUE", today.plusYears(1), today, today)).isEqualTo(CpeState.TO_RECOVER);
        assertThat(TelecomRules.cpeState("RECOVERY_DUE", today.plusYears(1), today.minusDays(1), today)).isEqualTo(CpeState.OVERDUE);
        assertThat(TelecomRules.cpeState("RECOVERY_DUE", null, null, today)).isEqualTo(CpeState.TO_RECOVER);
        assertThat(TelecomRules.cpeState("RECOVERY_DUE", today.minusDays(31), null, today)).isEqualTo(CpeState.OVERDUE);
        assertThat(TelecomRules.cpeState("RECOVERED", today.minusYears(1), null, today)).isEqualTo(CpeState.RECOVERED);
        assertThat(TelecomRules.cpeState("LOST", null, null, today)).isEqualTo(CpeState.LOST);
        assertThat(TelecomRules.cpeNumber(2026, 7)).isEqualTo("CPE-2026-00007").matches("^CPE-[0-9]{4}-[0-9]{5,}$");
        assertThat(TelecomRules.cpeNumber(2026, 123456)).isEqualTo("CPE-2026-123456");
    }

    @Test
    void supportRunsToTheLaterOfItsEndAndTheExtension() {
        assertThat(TelecomRules.supportState(null, null, today)).isEqualTo(SupportState.NO_DATE);
        assertThat(TelecomRules.supportState(today.minusDays(1), null, today)).isEqualTo(SupportState.ENDED);
        assertThat(TelecomRules.supportState(today, null, today)).isEqualTo(SupportState.ENDING);
        assertThat(TelecomRules.supportState(today.plusDays(180), null, today)).isEqualTo(SupportState.ENDING);
        assertThat(TelecomRules.supportState(today.plusDays(181), null, today)).isEqualTo(SupportState.SUPPORTED);
        assertThat(TelecomRules.supportState(today.minusYears(1), today.plusYears(2), today)).isEqualTo(SupportState.SUPPORTED);
        assertThat(TelecomRules.supportState(null, today.minusDays(3), today)).isEqualTo(SupportState.ENDED);
        assertThat(TelecomRules.later(today, null)).isEqualTo(today);
        assertThat(TelecomRules.later(today, today.plusDays(1))).isEqualTo(today.plusDays(1));
    }

    @Test
    void valuesAreCheckedAndTidied() {
        assertThat(TelecomRules.date("2027-03-31")).isEqualTo(LocalDate.of(2027, 3, 31));
        assertThat(TelecomRules.date("2027-03-31T00:00:00Z")).isEqualTo(LocalDate.of(2027, 3, 31));
        assertThat(TelecomRules.date("soon")).isNull();
        assertThat(TelecomRules.text("  Kofi  ", 10, "X")).isEqualTo("Kofi");
        assertThat(TelecomRules.text(" ", 10, "X")).isNull();
        assertThatThrownBy(() -> TelecomRules.text("x".repeat(11), 10, "TEXT_TOO_LONG")).isInstanceOf(ApiError.class);
        assertThat(TelecomRules.money(new BigDecimal("12.5"))).isEqualByComparingTo("12.50");
        assertThat(TelecomRules.money(null)).isNull();
        assertThatThrownBy(() -> TelecomRules.money(new BigDecimal("-1"))).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> TelecomRules.money(new BigDecimal("1.234"))).isInstanceOf(ApiError.class);
        assertThat(TelecomRules.position(null, null)).isNull();
        assertThat(TelecomRules.position(new BigDecimal("7.3399"), new BigDecimal("-2.3268"))).containsExactly(new BigDecimal("7.339900"),
                new BigDecimal("-2.326800"));
        assertThatThrownBy(() -> TelecomRules.position(BigDecimal.ONE, null)).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> TelecomRules.position(new BigDecimal("91"), BigDecimal.ZERO)).isInstanceOf(ApiError.class);
    }
}
