package com.pointregister.retail.application;

import com.pointregister.exception.ApiError;
import com.pointregister.retail.application.RetailRules.OutletFlag;
import com.pointregister.retail.application.RetailRules.RecoveryReason;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetailRulesTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 8);

    @Test
    void anOutletIsDueItsDaysAfterItsLastAuditOrItsFirstPlacement() {
        assertThat(RetailRules.auditDue(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 3, 1), 60)).isEqualTo(LocalDate.of(2026, 11, 30));
        assertThat(RetailRules.auditDue(null, LocalDate.of(2026, 9, 1), 90)).isEqualTo(LocalDate.of(2026, 11, 30));
        assertThat(RetailRules.auditDue(null, null, 90)).isNull();
        assertThat(RetailRules.daysOverdue(LocalDate.of(2026, 11, 30), TODAY)).isEqualTo(8);
        assertThat(RetailRules.daysOverdue(TODAY, TODAY)).isZero();
        assertThat(RetailRules.daysOverdue(null, TODAY)).isZero();
        assertThat(RetailRules.month(TODAY)).isEqualTo(LocalDate.of(2026, 12, 1));
        assertThat(RetailRules.lastMonth(TODAY)).isEqualTo(LocalDate.of(2026, 11, 1));
    }

    @Test
    void theRunBelowTheMinimumCountsBackFromTheNewestMonthUntilAFigureIsMissingOrEnough() {
        assertThat(RetailRules.monthsBelow(List.of(10, 12, 15, 50), 40)).isEqualTo(3);
        assertThat(RetailRules.monthsBelow(Arrays.asList(10, null, 15), 40)).isEqualTo(1);
        assertThat(RetailRules.monthsBelow(List.of(45, 10, 10), 40)).isZero();
        assertThat(RetailRules.monthsBelow(List.of(0, 0, 0), null)).as("no minimum").isZero();
        assertThat(RetailRules.below(null, 40)).isFalse();
        assertThat(RetailRules.below(39, 40)).isTrue();
        assertThat(RetailRules.below(40, 40)).isFalse();
    }

    @Test
    void anAssetIsACandidateWhenMissingShortThreeMonthsRunningOrSellingNothing() {
        assertThat(RetailRules.reasons(true, List.of(50, 60, 55), 40)).isEmpty();
        assertThat(RetailRules.reasons(false, List.of(50, 60, 55), 40)).containsExactly(RecoveryReason.NOT_FOUND);
        assertThat(RetailRules.reasons(null, List.of(10, 20, 30), 40)).containsExactly(RecoveryReason.BELOW_MINIMUM);
        assertThat(RetailRules.reasons(true, List.of(10, 20, 45), 40)).as("two months short").isEmpty();
        assertThat(RetailRules.reasons(true, List.of(0, 0, 0), 40)).containsExactlyInAnyOrder(RecoveryReason.BELOW_MINIMUM, RecoveryReason.NO_SALES);
        assertThat(RetailRules.reasons(true, List.of(0, 0, 0), null)).containsExactly(RecoveryReason.NO_SALES);
        assertThat(RetailRules.reasons(true, Arrays.asList(0, null, 0), null)).as("a month not in").isEmpty();
    }

    @Test
    void theFlagsFollowTheCountsAndAnOutletWithNothingPlacedHasOnlyThat() {
        assertThat(RetailRules.flags(0, null, TODAY, 0, 0, 0)).containsExactly(OutletFlag.NO_EQUIPMENT);
        assertThat(RetailRules.flags(2, TODAY, TODAY, 1, 1, 1)).containsExactlyInAnyOrder(OutletFlag.AUDIT_DUE, OutletFlag.NOT_FOUND,
                OutletFlag.BELOW_MINIMUM, OutletFlag.RECOVERY_OPEN);
        assertThat(RetailRules.flags(2, TODAY.plusDays(1), TODAY, 0, 0, 0)).isEmpty();
    }

    @Test
    void theInputsAreChecked() {
        assertThat(RetailRules.percent(9, 12)).isEqualByComparingTo("75.0");
        assertThat(RetailRules.percent(1, 0)).isNull();
        assertThat(RetailRules.integer("40")).isEqualTo(40);
        assertThat(RetailRules.integer("forty")).isNull();
        assertThat(RetailRules.text("  ", 10)).isNull();
        assertThatThrownBy(() -> RetailRules.auditDays(6)).isInstanceOf(ApiError.class).hasFieldOrPropertyWithValue("details", "DAYS_INVALID");
        assertThatThrownBy(() -> RetailRules.cases(-1)).isInstanceOf(ApiError.class).hasFieldOrPropertyWithValue("details", "CASES_INVALID");
        assertThatThrownBy(() -> RetailRules.cases(null)).isInstanceOf(ApiError.class).hasFieldOrPropertyWithValue("details", "CASES_REQUIRED");
        assertThatThrownBy(() -> RetailRules.text("x".repeat(11), 10)).isInstanceOf(ApiError.class);
    }
}
