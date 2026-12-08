package com.pointregister.ngo.application;

import com.pointregister.exception.ApiError;
import com.pointregister.ngo.application.NgoRules.GrantState;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The NGO pack's rules: grant states, what a grant paid, the fields it keeps on its assets, numbers and values. No Spring, no database. */
class NgoRulesTest {
    final LocalDate today = LocalDate.of(2026, 12, 8);

    @Test
    void aGrantEndsWithAWarningAndClosingIsFinal() {
        assertThat(NgoRules.grantState(false, null, today)).isEqualTo(GrantState.ACTIVE);
        assertThat(NgoRules.grantState(false, today.plusDays(91), today)).isEqualTo(GrantState.ACTIVE);
        assertThat(NgoRules.grantState(false, today.plusDays(90), today)).isEqualTo(GrantState.ENDING);
        assertThat(NgoRules.grantState(false, today, today)).isEqualTo(GrantState.ENDING);
        assertThat(NgoRules.grantState(false, today.minusDays(1), today)).isEqualTo(GrantState.ENDED);
        assertThat(NgoRules.grantState(true, today.plusYears(1), today)).isEqualTo(GrantState.CLOSED);
    }

    @Test
    void whatTheGrantPaidIsTheAmountRecordedElseItsShareOfTheCost() {
        assertThat(NgoRules.funded(new BigDecimal("1200"), new BigDecimal("50"), new BigDecimal("5000"))).isEqualByComparingTo("1200.00");
        assertThat(NgoRules.funded(null, new BigDecimal("60"), new BigDecimal("2500.00"))).isEqualByComparingTo("1500.00");
        assertThat(NgoRules.funded(null, null, new BigDecimal("999.99"))).isEqualByComparingTo("999.99");
        assertThat(NgoRules.funded(null, new BigDecimal("33.33"), new BigDecimal("100"))).isEqualByComparingTo("33.33");
        assertThat(NgoRules.funded(null, new BigDecimal("50"), null)).isNull();
    }

    @Test
    void aGrantKeepsItsDetailsOnTheTemplateFields() {
        Map<String, Object> f = NgoRules.grantFields("Global Water Fund", "GWF-2025-014", "Clean water for Bongo", LocalDate.of(2027, 6, 30),
                new BigDecimal("100.00"), "BENEFICIARY", true);
        assertThat(f).containsEntry("donor", "Global Water Fund").containsEntry("grant_number", "GWF-2025-014")
                .containsEntry("project_name", "Clean water for Bongo").containsEntry("project_end_date", "2027-06-30")
                .containsEntry("title_holder", "Beneficiary").containsEntry("disposal_needs_donor_approval", true);
        assertThat((BigDecimal) f.get("cost_share_percent")).isEqualByComparingTo("100").hasToString("100");
        assertThat(NgoRules.grantFields("D", "N", "P", null, new BigDecimal("62.50"), "ORGANISATION", false))
                .containsEntry("project_end_date", null).containsEntry("title_holder", "Organisation")
                .containsEntry("disposal_needs_donor_approval", false);
        assertThat(NgoRules.titleHolderOption("GOVERNMENT")).isEqualTo("Government");
        assertThat(NgoRules.titleHolderOption("DONOR")).isEqualTo("Donor");
    }

    @Test
    void numbersFollowTheirPatterns() {
        assertThat(NgoRules.approvalNumber(2026, 7)).isEqualTo("DAP-2026-00007").matches("^DAP-[0-9]{4}-[0-9]{5,}$");
        assertThat(NgoRules.handoverNumber(2026, 123456)).isEqualTo("PHO-2026-123456").matches("^PHO-[0-9]{4}-[0-9]{5,}$");
    }

    @Test
    void theReportPeriodDefaultsToTheGrantAndIsChecked() {
        LocalDate start = LocalDate.of(2025, 1, 15);
        assertThat(NgoRules.reportPeriod(null, null, start, today)).containsExactly(start, today);
        assertThat(NgoRules.reportPeriod(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 3, 31), start, today))
                .containsExactly(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 3, 31));
        assertThatThrownBy(() -> NgoRules.reportPeriod(today, today.minusDays(1), start, today)).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> NgoRules.reportPeriod(LocalDate.of(2000, 1, 1), today, start, today)).isInstanceOf(ApiError.class);
    }

    @Test
    void valuesAreCheckedAndTidied() {
        assertThat(NgoRules.text("  Bongo District  ", 20)).isEqualTo("Bongo District");
        assertThat(NgoRules.text(" ", 20)).isNull();
        assertThatThrownBy(() -> NgoRules.text("x".repeat(21), 20)).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> NgoRules.required(" ", 20, "Name it.", "NAME_REQUIRED")).isInstanceOf(ApiError.class).hasMessage("Name it.");
        assertThat(NgoRules.money(new BigDecimal("12.5"))).isEqualByComparingTo("12.50");
        assertThatThrownBy(() -> NgoRules.money(new BigDecimal("-1"))).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> NgoRules.money(new BigDecimal("1.234"))).isInstanceOf(ApiError.class);
        assertThat(NgoRules.share(new BigDecimal("100"))).isEqualByComparingTo("100.00");
        assertThat(NgoRules.share(null)).isNull();
        assertThatThrownBy(() -> NgoRules.share(BigDecimal.ZERO)).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> NgoRules.share(new BigDecimal("100.01"))).isInstanceOf(ApiError.class);
        assertThat(NgoRules.currency(" usd ")).isEqualTo("USD");
        assertThatThrownBy(() -> NgoRules.currency("dollars")).isInstanceOf(ApiError.class);
        assertThat(NgoRules.notFuture(today, today, "It")).isEqualTo(today);
        assertThatThrownBy(() -> NgoRules.notFuture(today.plusDays(1), today, "It")).isInstanceOf(ApiError.class);
    }

    @Test
    void assetsAreDistinctAndBounded() {
        UUID a = UUID.randomUUID();
        assertThat(NgoRules.assets(java.util.Arrays.asList(a, null, a))).containsExactly(a);
        assertThatThrownBy(() -> NgoRules.assets(List.of())).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> NgoRules.assets(java.util.stream.Stream.generate(UUID::randomUUID).limit(501).toList())).isInstanceOf(ApiError.class);
    }
}
