package com.pointregister.education.application;

import com.pointregister.education.domain.PupilLoan;
import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Education pack's rules: loan numbers, terms, due dates, copies of a set, returns and values. No Spring, no database. */
class EduRulesTest {
    final LocalDate today = LocalDate.of(2026, 12, 8);

    @Test
    void loanNumbersArePaddedByYear() {
        assertThat(EduRules.loanNumber(2026, 7)).isEqualTo("PLN-2026-00007");
        assertThat(EduRules.loanNumber(2026, 123456)).isEqualTo("PLN-2026-123456");
    }

    @Test
    void aTermIsUpcomingCurrentOrEnded() {
        LocalDate starts = today.minusDays(10), ends = today.plusDays(10);
        assertThat(EduRules.termState(starts, ends, today)).isEqualTo(EduRules.TermState.CURRENT);
        assertThat(EduRules.termState(starts, ends, starts)).isEqualTo(EduRules.TermState.CURRENT);
        assertThat(EduRules.termState(starts, ends, ends)).isEqualTo(EduRules.TermState.CURRENT);
        assertThat(EduRules.termState(starts, ends, starts.minusDays(1))).isEqualTo(EduRules.TermState.UPCOMING);
        assertThat(EduRules.termState(starts, ends, ends.plusDays(1))).isEqualTo(EduRules.TermState.ENDED);
    }

    @Test
    void aTermsReturnDayIsItsLastDayUnlessGiven() {
        LocalDate starts = today, ends = today.plusDays(90);
        assertThat(EduRules.termDates(starts, ends, null)).containsExactly(starts, ends, ends);
        assertThat(EduRules.termDates(starts, ends, ends.minusDays(3))).containsExactly(starts, ends, ends.minusDays(3));
        assertThat(EduRules.termDates(starts, ends, ends.plusDays(7))[2]).isEqualTo(ends.plusDays(7));
        assertCode(() -> EduRules.termDates(null, ends, null), "DATES_REQUIRED");
        assertCode(() -> EduRules.termDates(starts, null, null), "DATES_REQUIRED");
        assertCode(() -> EduRules.termDates(starts, starts.minusDays(1), null), "PERIOD_INVALID");
        assertCode(() -> EduRules.termDates(starts, ends, starts.minusDays(1)), "PERIOD_INVALID");
    }

    @Test
    void aLoanIsDueOnItsOwnDayElseTheTermsReturnDay() {
        assertThat(EduRules.dueOn(today.plusDays(5), today.plusDays(30), today)).isEqualTo(today.plusDays(5));
        assertThat(EduRules.dueOn(null, today.plusDays(30), today)).isEqualTo(today.plusDays(30));
        assertThat(EduRules.dueOn(today, null, today)).isEqualTo(today);
        assertCode(() -> EduRules.dueOn(null, null, today), "DUE_DATE_REQUIRED");
        assertCode(() -> EduRules.dueOn(today.minusDays(1), null, today), "DUE_BEFORE_LENT");
        assertCode(() -> EduRules.dueOn(null, today.minusDays(1), today), "DUE_BEFORE_LENT");
    }

    @Test
    void daysLateCountToTheReturnOrToday() {
        LocalDate due = today.minusDays(5);
        assertThat(EduRules.daysLate(due, null, today)).isEqualTo(5);
        assertThat(EduRules.daysLate(due, due.plusDays(2), today)).isEqualTo(2);
        assertThat(EduRules.daysLate(due, due, today)).isZero();
        assertThat(EduRules.daysLate(today.plusDays(3), null, today)).isZero();
    }

    @Test
    void aSetsCopiesAreAWholeNumberOfItsVolumes() {
        assertThat(EduRules.copies("24")).isEqualTo(24);
        assertThat(EduRules.copies(" 24 ")).isEqualTo(24);
        assertThat(EduRules.copies("24.0")).isEqualTo(24);
        assertThat(EduRules.copies("24.5")).isNull();
        assertThat(EduRules.copies("0")).isNull();
        assertThat(EduRules.copies("-3")).isNull();
        assertThat(EduRules.copies("many")).isNull();
        assertThat(EduRules.copies("99999999999")).isNull();
        assertThat(EduRules.copies(null)).isNull();
        assertThat(EduRules.copies(" ")).isNull();
        assertThat(EduRules.copiesLeft(24, 20)).isEqualTo(4);
        assertThat(EduRules.copiesLeft(24, 30)).isZero();
        assertThat(EduRules.copiesLeft(null, 0)).isNull();
    }

    @Test
    void aSingleAssetIsLentOneAtATimeASetUpToItsCopiesLeft() {
        assertThat(EduRules.quantity(null, null, "Laptop")).isEqualTo(1);
        assertThat(EduRules.quantity(1, null, "Laptop")).isEqualTo(1);
        assertCode(() -> EduRules.quantity(2, null, "Laptop"), "QUANTITY_INVALID");
        assertThat(EduRules.quantity(null, 5, "Set")).isEqualTo(1);
        assertThat(EduRules.quantity(5, 5, "Set")).isEqualTo(5);
        assertCode(() -> EduRules.quantity(6, 5, "Set"), "NOT_ENOUGH_COPIES");
        assertCode(() -> EduRules.quantity(1, 0, "Set"), "NOT_ENOUGH_COPIES");
        assertCode(() -> EduRules.quantity(0, 5, "Set"), "QUANTITY_INVALID");
        assertCode(() -> EduRules.quantity(EduRules.MAX_COPIES + 1, 1000, "Set"), "QUANTITY_INVALID");
    }

    @Test
    void aReturnIsAllByDefaultAndNoneIsLost() {
        assertThat(EduRules.returned(null, 3)).isEqualTo(3);
        assertThat(EduRules.returned(2, 3)).isEqualTo(2);
        assertThat(EduRules.returned(0, 3)).isZero();
        assertCode(() -> EduRules.returned(4, 3), "QUANTITY_INVALID");
        assertCode(() -> EduRules.returned(-1, 3), "QUANTITY_INVALID");
        assertThat(EduRules.statusAfterReturn(0)).isEqualTo(PupilLoan.Status.LOST);
        assertThat(EduRules.statusAfterReturn(1)).isEqualTo(PupilLoan.Status.RETURNED);
    }

    @Test
    void classNamesAreTidied() {
        assertThat(EduRules.className("  JHS   2 ")).isEqualTo("JHS 2");
        assertCode(() -> EduRules.className(" "), "CLASS_REQUIRED");
        assertCode(() -> EduRules.className(null), "CLASS_REQUIRED");
        assertCode(() -> EduRules.className("x".repeat(41)), "TEXT_TOO_LONG");
    }

    @Test
    void amountsAndCurrencies() {
        assertThat(EduRules.amount(new BigDecimal("95"))).isEqualByComparingTo("95.00").extracting(BigDecimal::scale).isEqualTo(2);
        assertThat(EduRules.amount(new BigDecimal("12.50"))).isEqualByComparingTo("12.5");
        assertThat(EduRules.amount(null)).isNull();
        assertCode(() -> EduRules.amount(BigDecimal.ZERO), "AMOUNT_INVALID");
        assertCode(() -> EduRules.amount(new BigDecimal("-1")), "AMOUNT_INVALID");
        assertCode(() -> EduRules.amount(new BigDecimal("1.005")), "AMOUNT_INVALID");
        assertCode(() -> EduRules.amount(new BigDecimal("1000000000")), "AMOUNT_INVALID");
        assertThat(EduRules.currency(" ghs ")).isEqualTo("GHS");
        assertCode(() -> EduRules.currency("cedi"), "CURRENCY_INVALID");
        assertCode(() -> EduRules.currency(null), "CURRENCY_INVALID");
    }

    @Test
    void textsAndDates() {
        assertThat(EduRules.text("  note ", 10)).isEqualTo("note");
        assertThat(EduRules.text("  ", 10)).isNull();
        assertCode(() -> EduRules.text("x".repeat(11), 10), "TEXT_TOO_LONG");
        assertCode(() -> EduRules.required(null, 10, "Give it.", "NAME_REQUIRED"), "NAME_REQUIRED");
        assertThat(EduRules.notFuture(today, today, "It")).isEqualTo(today);
        assertCode(() -> EduRules.notFuture(today.plusDays(1), today, "It"), "DATE_IN_FUTURE");
    }

    @Test
    void itemsDropBlanksAndRepeatsWithinTheCap() {
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        List<UUID> in = Arrays.asList(a, null, b, a);
        assertThat(EduRules.items(in, x -> x)).containsExactly(a, b);
        assertCode(() -> EduRules.items(null, (UUID x) -> x), "ITEMS_REQUIRED");
        assertCode(() -> EduRules.items(Arrays.asList((UUID) null), x -> x), "ITEMS_REQUIRED");
        List<UUID> many = new ArrayList<>();
        for (int i = 0; i <= EduRules.MAX_ITEMS; i++) many.add(UUID.randomUUID());
        assertCode(() -> EduRules.items(many, x -> x), "TOO_MANY_ITEMS");
    }

    private static void assertCode(Runnable r, String code) {
        assertThatThrownBy(r::run).isInstanceOf(ApiError.class).satisfies(e -> assertThat(((ApiError) e).getDetails()).isEqualTo(code));
    }
}
