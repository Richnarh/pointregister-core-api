package com.pointregister.rental.application;

import com.pointregister.exception.ApiError;
import com.pointregister.rental.domain.RentalCharge.Status;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RentalRulesTest {
    private static final OffsetDateTime END = OffsetDateTime.of(2026, 12, 6, 18, 0, 0, 0, ZoneOffset.UTC);

    @Test
    void aReturnIsLateAfterTwoHoursAndAnyPartOfADayCounts() {
        assertThat(RentalRules.daysLate(END, END.minusHours(3))).isZero();
        assertThat(RentalRules.daysLate(END, END.plusHours(2))).isZero();
        assertThat(RentalRules.daysLate(END, END.plusHours(3))).isEqualTo(1);
        assertThat(RentalRules.daysLate(END, END.plusHours(24))).isEqualTo(1);
        assertThat(RentalRules.daysLate(END, END.plusHours(25))).isEqualTo(2);
        assertThat(RentalRules.daysLate(null, END)).isZero();
        assertThat(RentalRules.number("RI", 2026, 7)).isEqualTo("RI-2026-00007");
    }

    @Test
    void backAndMissingMakeUpWhatWentOutAndDamagedAreAmongThoseBack() {
        RentalRules.counts(200, 196, 6, 4);
        RentalRules.counts(1, 1, 1, 0);
        RentalRules.counts(1, 0, 0, 1);
        assertThatThrownBy(() -> RentalRules.counts(200, 190, 0, 5)).isInstanceOf(ApiError.class).hasFieldOrPropertyWithValue("details", "COUNT_INVALID");
        assertThatThrownBy(() -> RentalRules.counts(10, 5, 6, 5)).isInstanceOf(ApiError.class).hasFieldOrPropertyWithValue("details", "COUNT_INVALID");
        assertThatThrownBy(() -> RentalRules.counts(10, 11, 0, -1)).isInstanceOf(ApiError.class).hasFieldOrPropertyWithValue("details", "COUNT_INVALID");
    }

    @Test
    void chargesAndAmounts() {
        assertThat(RentalRules.damagedEach(new BigDecimal("45"))).isEqualByComparingTo("22.50");
        assertThat(RentalRules.damagedEach(null)).isNull();
        assertThat(RentalRules.charge(new BigDecimal("22.50"), 6)).isEqualByComparingTo("135.00");
        assertThat(RentalRules.money(new BigDecimal("10.5"))).isEqualByComparingTo("10.50");
        assertThatThrownBy(() -> RentalRules.money(new BigDecimal("-1"))).hasFieldOrPropertyWithValue("details", "AMOUNT_INVALID");
        assertThatThrownBy(() -> RentalRules.money(new BigDecimal("1.234"))).hasFieldOrPropertyWithValue("details", "AMOUNT_INVALID");
        assertThat(RentalRules.decimal(" 45 ")).isEqualByComparingTo("45");
        assertThat(RentalRules.decimal("lots")).isNull();
        assertThat(RentalRules.text("  ", 10)).isNull();
        assertThatThrownBy(() -> RentalRules.text("x".repeat(11), 10)).hasFieldOrPropertyWithValue("details", "TEXT_TOO_LONG");
    }

    @Test
    void aChargeGoesFromOpenToInvoicedDeductedOrWaivedAndFromInvoicedToPaidOrWaived() {
        RentalRules.requireStep(Status.OPEN, Status.INVOICED);
        RentalRules.requireStep(Status.OPEN, Status.DEDUCTED);
        RentalRules.requireStep(Status.OPEN, Status.WAIVED);
        RentalRules.requireStep(Status.INVOICED, Status.PAID);
        RentalRules.requireStep(Status.INVOICED, Status.WAIVED);
        assertThatThrownBy(() -> RentalRules.requireStep(Status.OPEN, Status.PAID)).hasFieldOrPropertyWithValue("details", "STATUS_INVALID");
        assertThatThrownBy(() -> RentalRules.requireStep(Status.PAID, Status.OPEN)).hasFieldOrPropertyWithValue("details", "STATUS_INVALID");
        assertThatThrownBy(() -> RentalRules.requireStep(Status.DEDUCTED, Status.WAIVED)).hasFieldOrPropertyWithValue("details", "STATUS_INVALID");
    }

    @Test
    void daysInAWindowAndPercent() {
        LocalDate from = LocalDate.of(2026, 11, 1);
        LocalDate to = LocalDate.of(2026, 11, 30);
        assertThat(RentalRules.overlapDays(LocalDate.of(2026, 10, 30), LocalDate.of(2026, 11, 2), from, to)).isEqualTo(2);
        assertThat(RentalRules.overlapDays(LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 10), from, to)).isEqualTo(1);
        assertThat(RentalRules.overlapDays(LocalDate.of(2026, 12, 1), LocalDate.of(2026, 12, 3), from, to)).isZero();
        assertThat(RentalRules.percent(15, 30)).isEqualByComparingTo("50.0");
        assertThat(RentalRules.percent(40, 30)).isEqualByComparingTo("100.0");
        assertThat(RentalRules.percent(1, 0)).isNull();
    }
}
