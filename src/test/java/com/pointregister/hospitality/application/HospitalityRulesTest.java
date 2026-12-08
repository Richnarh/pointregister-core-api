package com.pointregister.hospitality.application;

import com.pointregister.exception.ApiError;
import com.pointregister.hospitality.domain.GuestDamage;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Hospitality pack's rules: a room's flags, a damage charge's steps, linen against its par level. No Spring, no database. */
class HospitalityRulesTest {
    final LocalDate today = LocalDate.of(2026, 12, 7);

    @Test
    void aRoomsFlags() {
        // never checked: due today
        assertThat(HospitalityRules.roomFlags(null, false, 7, 0, 0, today)).containsExactly(HospitalityRules.RoomFlag.CHECKLIST_DUE);
        assertThat(HospitalityRules.checklistDue(null, 7, today)).isEqualTo(today);
        // checked a week ago: due today, not yet late; eight days ago: due
        assertThat(HospitalityRules.roomFlags(today.minusDays(7), false, 7, 0, 0, today)).isEmpty();
        assertThat(HospitalityRules.roomFlags(today.minusDays(8), false, 7, 0, 0, today)).containsExactly(HospitalityRules.RoomFlag.CHECKLIST_DUE);
        assertThat(HospitalityRules.checklistDue(today.minusDays(2), 7, today)).isEqualTo(today.plusDays(5));
        assertThat(HospitalityRules.roomFlags(today.minusDays(1), true, 7, 2, 1, today)).containsExactlyInAnyOrder(
                HospitalityRules.RoomFlag.CHECKLIST_FAILED, HospitalityRules.RoomFlag.DAMAGE_OPEN, HospitalityRules.RoomFlag.ITEM_BROKEN);
    }

    @Test
    void aChargeIsChargedThenPaidOrWaived() {
        HospitalityRules.requireStep(GuestDamage.Status.OPEN, GuestDamage.Status.CHARGED);
        HospitalityRules.requireStep(GuestDamage.Status.OPEN, GuestDamage.Status.WAIVED);
        HospitalityRules.requireStep(GuestDamage.Status.CHARGED, GuestDamage.Status.PAID);
        HospitalityRules.requireStep(GuestDamage.Status.CHARGED, GuestDamage.Status.WAIVED);
        assertThatThrownBy(() -> HospitalityRules.requireStep(GuestDamage.Status.OPEN, GuestDamage.Status.PAID)).isInstanceOf(ApiError.class)
                .hasMessageContaining("open");
        assertThatThrownBy(() -> HospitalityRules.requireStep(GuestDamage.Status.PAID, GuestDamage.Status.WAIVED)).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> HospitalityRules.requireStep(GuestDamage.Status.WAIVED, GuestDamage.Status.CHARGED)).isInstanceOf(ApiError.class);
        assertThat(HospitalityRules.number(2026, 42)).isEqualTo("GD-2026-00042");
    }

    @Test
    void linenAgainstItsPar() {
        assertThat(HospitalityRules.shortfall(150, 200)).isEqualTo(50);
        assertThat(HospitalityRules.shortfall(220, 200)).isZero();
        assertThat(HospitalityRules.shortfall(10, null)).isZero();
        assertThat(HospitalityRules.parPercent(150, 200)).isEqualByComparingTo("75.0");
        assertThat(HospitalityRules.parPercent(5, null)).isNull();
        assertThat(HospitalityRules.charge(new BigDecimal("45"), 3)).isEqualByComparingTo("135.00");
        assertThat(HospitalityRules.charge(null, 3)).isNull();
        assertThat(HospitalityRules.integer("12")).isEqualTo(12);
        assertThat(HospitalityRules.integer("x")).isNull();
    }
}
