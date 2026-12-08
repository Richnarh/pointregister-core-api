package com.pointregister.business.application;

import com.pointregister.business.domain.EquipmentRequest;
import com.pointregister.business.domain.InsuranceClaim;
import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BusinessRulesTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 8);

    @Test
    void numbersAndRequestSteps() {
        assertThat(BusinessRules.number("ER", 2026, 7)).isEqualTo("ER-2026-00007");
        BusinessRules.requireStep(EquipmentRequest.Status.SUBMITTED, EquipmentRequest.Status.APPROVED);
        BusinessRules.requireStep(EquipmentRequest.Status.APPROVED, EquipmentRequest.Status.FULFILLED);
        BusinessRules.requireStep(EquipmentRequest.Status.ORDERED, EquipmentRequest.Status.CANCELLED);
        assertThatThrownBy(() -> BusinessRules.requireStep(EquipmentRequest.Status.SUBMITTED, EquipmentRequest.Status.FULFILLED))
                .isInstanceOf(ApiError.class).hasMessageContaining("submitted request cannot become fulfilled");
        assertThatThrownBy(() -> BusinessRules.requireStep(EquipmentRequest.Status.DECLINED, EquipmentRequest.Status.APPROVED))
                .isInstanceOf(ApiError.class);
        assertThat(BusinessRules.overdue(EquipmentRequest.Status.APPROVED, TODAY.minusDays(1), TODAY)).isTrue();
        assertThat(BusinessRules.overdue(EquipmentRequest.Status.FULFILLED, TODAY.minusDays(1), TODAY)).isFalse();
        assertThat(BusinessRules.overdue(EquipmentRequest.Status.SUBMITTED, TODAY, TODAY)).isFalse();
        assertThat(BusinessRules.overdue(EquipmentRequest.Status.SUBMITTED, null, TODAY)).isFalse();
    }

    @Test
    void claimSteps() {
        BusinessRules.requireStep(InsuranceClaim.Status.LODGED, InsuranceClaim.Status.UNDER_ASSESSMENT);
        BusinessRules.requireStep(InsuranceClaim.Status.UNDER_ASSESSMENT, InsuranceClaim.Status.REJECTED);
        BusinessRules.requireStep(InsuranceClaim.Status.APPROVED, InsuranceClaim.Status.SETTLED);
        assertThatThrownBy(() -> BusinessRules.requireStep(InsuranceClaim.Status.LODGED, InsuranceClaim.Status.SETTLED)).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> BusinessRules.requireStep(InsuranceClaim.Status.APPROVED, InsuranceClaim.Status.WITHDRAWN)).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> BusinessRules.requireStep(InsuranceClaim.Status.SETTLED, InsuranceClaim.Status.APPROVED)).isInstanceOf(ApiError.class);
        assertThat(BusinessRules.open(InsuranceClaim.Status.APPROVED)).isTrue();
        assertThat(BusinessRules.open(InsuranceClaim.Status.REJECTED)).isFalse();
    }

    @Test
    void policyStatusOnADay() {
        LocalDate start = TODAY.minusDays(100);
        assertThat(BusinessRules.policyStatus(start, TODAY.plusDays(31), null, TODAY)).isEqualTo(BusinessRules.PolicyStatus.ACTIVE);
        assertThat(BusinessRules.policyStatus(start, TODAY.plusDays(30), null, TODAY)).isEqualTo(BusinessRules.PolicyStatus.EXPIRING);
        assertThat(BusinessRules.policyStatus(start, TODAY, null, TODAY)).isEqualTo(BusinessRules.PolicyStatus.EXPIRING);
        assertThat(BusinessRules.policyStatus(start, TODAY.minusDays(1), null, TODAY)).isEqualTo(BusinessRules.PolicyStatus.EXPIRED);
        assertThat(BusinessRules.policyStatus(TODAY.plusDays(1), TODAY.plusDays(400), null, TODAY)).isEqualTo(BusinessRules.PolicyStatus.UPCOMING);
        assertThat(BusinessRules.policyStatus(start, TODAY.plusDays(200), TODAY, TODAY)).isEqualTo(BusinessRules.PolicyStatus.CANCELLED);
        assertThat(BusinessRules.policyStatus(start, TODAY.plusDays(200), TODAY.plusDays(1), TODAY)).isEqualTo(BusinessRules.PolicyStatus.ACTIVE);
    }

    @Test
    void coverOnADay() {
        LocalDate start = LocalDate.of(2026, 1, 1);
        LocalDate end = LocalDate.of(2026, 12, 31);
        assertThat(BusinessRules.covers(start, end, null, start)).isTrue();
        assertThat(BusinessRules.covers(start, end, null, end)).isTrue();
        assertThat(BusinessRules.covers(start, end, null, end.plusDays(1))).isFalse();
        assertThat(BusinessRules.covers(start, end, null, start.minusDays(1))).isFalse();
        LocalDate cancelled = LocalDate.of(2026, 6, 1);
        assertThat(BusinessRules.covers(start, end, cancelled, cancelled.minusDays(1))).isTrue();
        assertThat(BusinessRules.covers(start, end, cancelled, cancelled)).isFalse();
    }

    @Test
    void renewalPeriodFollowsTheOldOne() {
        LocalDate[] p = BusinessRules.renewalPeriod(LocalDate.of(2025, 3, 1), LocalDate.of(2026, 2, 28), null, null);
        assertThat(p[0]).isEqualTo(LocalDate.of(2026, 3, 1));
        assertThat(p[1]).isEqualTo(LocalDate.of(2027, 2, 28));
        LocalDate[] given = BusinessRules.renewalPeriod(LocalDate.of(2025, 3, 1), LocalDate.of(2026, 2, 28), LocalDate.of(2026, 4, 1),
                LocalDate.of(2026, 9, 30));
        assertThat(given).containsExactly(LocalDate.of(2026, 4, 1), LocalDate.of(2026, 9, 30));
        assertThatThrownBy(() -> BusinessRules.renewalPeriod(LocalDate.of(2025, 3, 1), LocalDate.of(2026, 2, 28), LocalDate.of(2026, 4, 1),
                LocalDate.of(2026, 4, 1))).isInstanceOf(ApiError.class).extracting(e -> ((ApiError) e).getDetails()).isEqualTo("PERIOD_INVALID");
        assertThatThrownBy(() -> BusinessRules.period(TODAY, TODAY.plusYears(11))).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> BusinessRules.period(null, TODAY)).isInstanceOf(ApiError.class)
                .extracting(e -> ((ApiError) e).getDetails()).isEqualTo("PERIOD_REQUIRED");
    }

    @Test
    void amountsCurrencyTextAndAssets() {
        assertThat(BusinessRules.money(new BigDecimal("12.5"))).isEqualByComparingTo("12.50");
        assertThat(BusinessRules.money(null)).isNull();
        assertThatThrownBy(() -> BusinessRules.money(new BigDecimal("-1"))).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> BusinessRules.money(new BigDecimal("1.005"))).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> BusinessRules.money(new BigDecimal("1000000000"))).isInstanceOf(ApiError.class);
        assertThat(BusinessRules.sumInsured(new BigDecimal("2500000000"))).isEqualByComparingTo("2500000000.00");
        assertThat(BusinessRules.currency(" usd ", "GHS")).isEqualTo("USD");
        assertThat(BusinessRules.currency(null, "GHS")).isEqualTo("GHS");
        assertThatThrownBy(() -> BusinessRules.currency("CEDI", "GHS")).isInstanceOf(ApiError.class);
        assertThat(BusinessRules.text("  ", 10)).isNull();
        assertThatThrownBy(() -> BusinessRules.text("x".repeat(11), 10)).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> BusinessRules.required(" ", 10, "item", "ITEM_REQUIRED")).isInstanceOf(ApiError.class)
                .extracting(e -> ((ApiError) e).getDetails()).isEqualTo("ITEM_REQUIRED");
        assertThat(BusinessRules.quantity(null)).isEqualTo(1);
        assertThatThrownBy(() -> BusinessRules.quantity(51)).isInstanceOf(ApiError.class);
        UUID a = UUID.randomUUID();
        UUID b = UUID.randomUUID();
        assertThat(BusinessRules.assets(Arrays.asList(a, null, b, a))).containsExactly(a, b);
        assertThatThrownBy(() -> BusinessRules.assets(List.of())).isInstanceOf(ApiError.class);
        assertThat(BusinessRules.average(10, 4)).isEqualByComparingTo("2.5");
        assertThat(BusinessRules.average(0, 0)).isNull();
        assertThatThrownBy(() -> BusinessRules.past(TODAY.plusDays(1), TODAY)).isInstanceOf(ApiError.class);
        assertThat(BusinessRules.past(null, TODAY)).isEqualTo(TODAY);
        assertThatThrownBy(() -> BusinessRules.notBefore(TODAY.minusDays(1), TODAY, "today")).isInstanceOf(ApiError.class);
    }
}
