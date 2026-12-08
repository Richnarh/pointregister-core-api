package com.pointregister.energy.application;

import com.pointregister.energy.application.EnergyRules.ActionState;
import com.pointregister.energy.application.EnergyRules.CertificateState;
import com.pointregister.energy.application.EnergyRules.Kind;
import com.pointregister.energy.application.EnergyRules.RoundState;
import com.pointregister.energy.application.EnergyRules.Severity;
import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Energy pack's rules: certificate states and fields, HSE rounds and actions. No Spring, no database. */
class EnergyRulesTest {
    final LocalDate today = LocalDate.of(2026, 12, 7);

    @Test
    void certificatesExpireWithAWarningAndAReplacedOneIsDone() {
        assertThat(EnergyRules.certificateState(null, false, today)).isEqualTo(CertificateState.NO_EXPIRY);
        assertThat(EnergyRules.certificateState(today.minusDays(1), false, today)).isEqualTo(CertificateState.EXPIRED);
        assertThat(EnergyRules.certificateState(today, false, today)).isEqualTo(CertificateState.EXPIRING);
        assertThat(EnergyRules.certificateState(today.plusDays(60), false, today)).isEqualTo(CertificateState.EXPIRING);
        assertThat(EnergyRules.certificateState(today.plusDays(61), false, today)).isEqualTo(CertificateState.VALID);
        assertThat(EnergyRules.certificateState(today.minusYears(1), true, today)).isEqualTo(CertificateState.REPLACED);
    }

    @Test
    void eachKindKeepsItsTemplateField() {
        assertThat(EnergyRules.dateField(Kind.NPA_LICENCE)).isEqualTo("npa_licence_expiry");
        assertThat(EnergyRules.dateField(Kind.EPA_PERMIT)).isEqualTo("epa_permit_expiry");
        assertThat(EnergyRules.dateField(Kind.PRESSURE_TEST)).isEqualTo("pressure_test_due");
        assertThat(EnergyRules.dateField(Kind.CALIBRATION)).isEqualTo("calibration_due");
        assertThat(EnergyRules.dateField(Kind.FIRE_CERTIFICATE)).isEqualTo("fire_certificate_expiry");
        assertThat(EnergyRules.dateField(Kind.INSURANCE)).isEqualTo("insurance_expiry");
        assertThat(EnergyRules.dateField(Kind.OTHER)).isNull();
        assertThat(EnergyRules.numberField(Kind.NPA_LICENCE)).isEqualTo("npa_licence_number");
        assertThat(EnergyRules.numberField(Kind.INSURANCE)).isNull();
        for (Kind k : Kind.values()) assertThat(EnergyRules.label(k)).isNotBlank();
    }

    @Test
    void aRoundIsDueFromItsStartThenFromItsLastInspection() {
        LocalDate start = today.minusDays(10);
        assertThat(EnergyRules.nextDue(start, 30, null)).isEqualTo(start);
        assertThat(EnergyRules.nextDue(start, 30, today.minusDays(2))).isEqualTo(today.plusDays(28));
        // an inspection from before the round began does not count
        assertThat(EnergyRules.nextDue(start, 30, start.minusDays(1))).isEqualTo(start);
        assertThat(EnergyRules.roundState(true, today.minusDays(1), 30, today)).isEqualTo(RoundState.OVERDUE);
        assertThat(EnergyRules.roundState(true, today, 30, today)).isEqualTo(RoundState.DUE);
        assertThat(EnergyRules.roundState(true, today.plusDays(7), 30, today)).isEqualTo(RoundState.DUE);
        assertThat(EnergyRules.roundState(true, today.plusDays(8), 30, today)).isEqualTo(RoundState.OK);
        // a daily round is due only on the day
        assertThat(EnergyRules.roundState(true, today.plusDays(1), 1, today)).isEqualTo(RoundState.DUE);
        assertThat(EnergyRules.roundState(true, today.plusDays(2), 1, today)).isEqualTo(RoundState.OK);
        assertThat(EnergyRules.roundState(false, today.minusDays(40), 30, today)).isEqualTo(RoundState.PAUSED);
    }

    @Test
    void actionsAreOverduePastTheirDateAndGetADefaultTimeToFix() {
        assertThat(EnergyRules.actionState("OPEN", today, today)).isEqualTo(ActionState.OPEN);
        assertThat(EnergyRules.actionState("OPEN", null, today)).isEqualTo(ActionState.OPEN);
        assertThat(EnergyRules.actionState("OPEN", today.minusDays(1), today)).isEqualTo(ActionState.OVERDUE);
        assertThat(EnergyRules.actionState("DONE", today.minusDays(9), today)).isEqualTo(ActionState.DONE);
        assertThat(EnergyRules.actionState("CANCELLED", null, today)).isEqualTo(ActionState.CANCELLED);
        assertThat(EnergyRules.daysToFix(Severity.CRITICAL)).isEqualTo(1);
        assertThat(EnergyRules.daysToFix(Severity.HIGH)).isEqualTo(7);
        assertThat(EnergyRules.daysToFix(Severity.MEDIUM)).isEqualTo(30);
        assertThat(EnergyRules.daysToFix(Severity.LOW)).isEqualTo(90);
        assertThat(EnergyRules.actionNumber(2026, 42)).isEqualTo("HSE-2026-00042").matches("^HSE-[0-9]{4}-[0-9]{5,}$");
    }

    @Test
    void passRatesAndText() {
        assertThat(EnergyRules.passRate(0, 0)).isNull();
        assertThat(EnergyRules.passRate(2, 3)).isEqualByComparingTo("66.7");
        assertThat(EnergyRules.passRate(5, 5)).isEqualByComparingTo("100.0");
        assertThat(EnergyRules.text("  Tema depot ", 20)).isEqualTo("Tema depot");
        assertThat(EnergyRules.text(" ", 20)).isNull();
        assertThatThrownBy(() -> EnergyRules.text("x".repeat(21), 20)).isInstanceOf(ApiError.class);
    }
}
