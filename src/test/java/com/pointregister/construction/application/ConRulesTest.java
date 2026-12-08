package com.pointregister.construction.application;

import com.pointregister.construction.domain.PlantHire;
import com.pointregister.construction.domain.Project;
import com.pointregister.construction.domain.StatutoryInspection;
import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Construction pack's rules: hire numbers and states, days and costs, plant log hours, statutory examinations. No Spring, no database. */
class ConRulesTest {
    final LocalDate today = LocalDate.of(2026, 12, 8);

    private static String code(Throwable t) {
        return ((ApiError) t).getDetails();
    }

    @Test
    void hireNumbersArePaddedByYear() {
        assertThat(ConRules.hireNumber(2026, 7)).isEqualTo("HIR-2026-00007");
        assertThat(ConRules.hireNumber(2026, 123456)).isEqualTo("HIR-2026-123456");
    }

    @Test
    void aHireIsOnDueOffOverdueOrOffHired() {
        assertThat(ConRules.hireState(PlantHire.Status.OFF_HIRED, today.minusDays(30), today)).isEqualTo(ConRules.HireState.OFF_HIRED);
        assertThat(ConRules.hireState(PlantHire.Status.ON_HIRE, null, today)).isEqualTo(ConRules.HireState.ON_HIRE);
        assertThat(ConRules.hireState(PlantHire.Status.ON_HIRE, today.minusDays(1), today)).isEqualTo(ConRules.HireState.OVERDUE);
        assertThat(ConRules.hireState(PlantHire.Status.ON_HIRE, today, today)).isEqualTo(ConRules.HireState.DUE_OFF);
        assertThat(ConRules.hireState(PlantHire.Status.ON_HIRE, today.plusDays(3), today)).isEqualTo(ConRules.HireState.DUE_OFF);
        assertThat(ConRules.hireState(PlantHire.Status.ON_HIRE, today.plusDays(4), today)).isEqualTo(ConRules.HireState.ON_HIRE);
    }

    @Test
    void daysAreCountedBothEndsWithinThePeriod() {
        LocalDate start = today.minusDays(9);
        assertThat(ConRules.daysIn(start, null, today, null, null)).isEqualTo(10);
        assertThat(ConRules.daysIn(start, today.minusDays(5), today, null, null)).isEqualTo(5);
        assertThat(ConRules.daysIn(start, null, today, today.minusDays(2), null)).isEqualTo(3);
        assertThat(ConRules.daysIn(start, null, today, null, start)).isEqualTo(1);
        assertThat(ConRules.daysIn(start, null, today, today.plusDays(1), null)).isZero();
    }

    @Test
    void anAllocationIsNotChargedForItsReleaseDayUnlessItCameAndWentTheSameDay() {
        LocalDate on = today.minusDays(9);
        assertThat(ConRules.allocationDays(on, null, today, null, null)).isEqualTo(10);
        assertThat(ConRules.allocationDays(on, today, today, null, null)).isEqualTo(9);
        assertThat(ConRules.allocationDays(on, on, today, null, null)).isEqualTo(1);
        assertThat(ConRules.allocationDays(on, on.plusDays(1), today, null, null)).isEqualTo(1);
    }

    @Test
    void hireCostIsProRataByTheRateUnit() {
        assertThat(ConRules.hireCost(new BigDecimal("700"), PlantHire.RateUnit.WEEK, 10)).isEqualByComparingTo("1000.00");
        assertThat(ConRules.hireCost(new BigDecimal("3000"), PlantHire.RateUnit.MONTH, 45)).isEqualByComparingTo("4500.00");
        assertThat(ConRules.hireCost(new BigDecimal("100"), PlantHire.RateUnit.WEEK, 1)).isEqualByComparingTo("14.29");
        assertThat(ConRules.hireCost(new BigDecimal("250"), PlantHire.RateUnit.DAY, 3)).isEqualByComparingTo("750.00");
        assertThat(ConRules.allocationCost(null, 5)).isNull();
        assertThat(ConRules.allocationCost(new BigDecimal("12.5"), 4)).isEqualByComparingTo("50.00");
    }

    @Test
    void logHoursAreTenthsUpTo24AndADayHasSome() {
        assertThat(ConRules.hours(null)).isEqualByComparingTo("0");
        assertThat(ConRules.hours(new BigDecimal("7.5"))).isEqualByComparingTo("7.5");
        assertThatThrownBy(() -> ConRules.hours(new BigDecimal("7.25"))).satisfies(t -> assertThat(code(t)).isEqualTo("HOURS_INVALID"));
        assertThatThrownBy(() -> ConRules.hours(new BigDecimal("-1"))).satisfies(t -> assertThat(code(t)).isEqualTo("HOURS_INVALID"));
        assertThatThrownBy(() -> ConRules.hours(new BigDecimal("24.1"))).satisfies(t -> assertThat(code(t)).isEqualTo("HOURS_INVALID"));
        BigDecimal z = BigDecimal.ZERO;
        assertThatThrownBy(() -> ConRules.dayHours(z, z, z)).satisfies(t -> assertThat(code(t)).isEqualTo("HOURS_INVALID"));
        assertThatThrownBy(() -> ConRules.dayHours(new BigDecimal("20"), new BigDecimal("4"), new BigDecimal("0.1")))
                .satisfies(t -> assertThat(code(t)).isEqualTo("HOURS_INVALID"));
        ConRules.dayHours(new BigDecimal("8"), new BigDecimal("1"), z);
    }

    @Test
    void percentagesHaveOneDecimalAndNoneOfNothing() {
        assertThat(ConRules.percent(new BigDecimal("1"), new BigDecimal("3"))).isEqualByComparingTo("33.3");
        assertThat(ConRules.percent(BigDecimal.ONE, BigDecimal.ZERO)).isNull();
    }

    @Test
    void theNextExaminationDefaultsByKind() {
        assertThat(ConRules.nextDue(StatutoryInspection.Kind.THOROUGH_EXAMINATION, today, null)).isEqualTo(today.plusMonths(12));
        assertThat(ConRules.nextDue(StatutoryInspection.Kind.PRESSURE_TEST, today, null)).isEqualTo(today.plusMonths(12));
        assertThat(ConRules.nextDue(StatutoryInspection.Kind.SCAFFOLD_INSPECTION, today, null)).isEqualTo(today.plusDays(7));
        assertThat(ConRules.nextDue(StatutoryInspection.Kind.ELECTRICAL_TEST, today, null)).isEqualTo(today.plusMonths(3));
        assertThat(ConRules.nextDue(StatutoryInspection.Kind.THOROUGH_EXAMINATION, today, today.plusMonths(6))).isEqualTo(today.plusMonths(6));
        assertThatThrownBy(() -> ConRules.nextDue(StatutoryInspection.Kind.OTHER, today, null))
                .satisfies(t -> assertThat(code(t)).isEqualTo("NEXT_DUE_REQUIRED"));
        assertThatThrownBy(() -> ConRules.nextDue(StatutoryInspection.Kind.OTHER, today, today.minusDays(1)))
                .satisfies(t -> assertThat(code(t)).isEqualTo("DATE_INVALID"));
    }

    @Test
    void anExaminationIsValidDueSoonOverdueOrFailed() {
        var crane = StatutoryInspection.Kind.THOROUGH_EXAMINATION;
        var scaffold = StatutoryInspection.Kind.SCAFFOLD_INSPECTION;
        var pass = StatutoryInspection.Result.PASS;
        assertThat(ConRules.statutoryState(crane, StatutoryInspection.Result.FAIL, today.plusYears(1), today)).isEqualTo(ConRules.StatutoryState.FAILED);
        assertThat(ConRules.statutoryState(crane, pass, today.minusDays(1), today)).isEqualTo(ConRules.StatutoryState.OVERDUE);
        assertThat(ConRules.statutoryState(crane, pass, today.plusDays(30), today)).isEqualTo(ConRules.StatutoryState.DUE_SOON);
        assertThat(ConRules.statutoryState(crane, pass, today.plusDays(31), today)).isEqualTo(ConRules.StatutoryState.VALID);
        assertThat(ConRules.statutoryState(scaffold, pass, today.plusDays(2), today)).isEqualTo(ConRules.StatutoryState.DUE_SOON);
        assertThat(ConRules.statutoryState(scaffold, pass, today.plusDays(3), today)).isEqualTo(ConRules.StatutoryState.VALID);
        assertThat(ConRules.statutoryState(crane, StatutoryInspection.Result.PASS_WITH_DEFECTS, today, today))
                .isEqualTo(ConRules.StatutoryState.DUE_SOON);
        assertThat(ConRules.fitForUse(ConRules.StatutoryState.DUE_SOON)).isTrue();
        assertThat(ConRules.fitForUse(ConRules.StatutoryState.OVERDUE)).isFalse();
        assertThat(ConRules.fitForUse(ConRules.StatutoryState.FAILED)).isFalse();
    }

    @Test
    void aProjectIsClosedOnlyByItsOwnStep() {
        assertThat(ConRules.open(Project.Status.ON_HOLD)).isTrue();
        assertThat(ConRules.open(Project.Status.COMPLETED)).isFalse();
        assertThat(ConRules.status(Project.Status.ACTIVE)).isEqualTo(Project.Status.ACTIVE);
        assertThat(ConRules.status(null)).isNull();
        assertThatThrownBy(() -> ConRules.status(Project.Status.CANCELLED)).satisfies(t -> assertThat(code(t)).isEqualTo("STATUS_INVALID"));
    }

    @Test
    void projectCodesAreTidiedUpperCase() {
        assertThat(ConRules.code("  rwc 25   007 ")).isEqualTo("RWC 25 007");
        assertThatThrownBy(() -> ConRules.code(" ")).satisfies(t -> assertThat(code(t)).isEqualTo("CODE_REQUIRED"));
        assertThatThrownBy(() -> ConRules.code("x".repeat(31))).satisfies(t -> assertThat(code(t)).isEqualTo("TEXT_TOO_LONG"));
    }
}
