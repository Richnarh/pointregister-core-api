package com.pointregister.religious.application;

import com.pointregister.exception.ApiError;
import com.pointregister.religious.domain.Resolution;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Religious pack's rules: hire charges, numbers, the trustees' quorum and outcome. No Spring, no database. */
class ReligiousRulesTest {
    final OffsetDateTime sat = OffsetDateTime.of(2026, 12, 12, 8, 0, 0, 0, ZoneOffset.UTC);

    @Test
    void aHireIsChargedByTheStartedDay() {
        assertThat(ReligiousRules.days(sat, sat.plusHours(10))).isEqualTo(1);
        assertThat(ReligiousRules.days(sat, sat.plusHours(24))).isEqualTo(1);
        assertThat(ReligiousRules.days(sat, sat.plusHours(25))).isEqualTo(2);
        // 100 chairs at GHS 2 a day for two days, and two canopies at GHS 150
        assertThat(ReligiousRules.charge(new BigDecimal("2"), 100, 2)).isEqualByComparingTo("400");
        assertThat(ReligiousRules.charge(new BigDecimal("150"), 2, 2)).isEqualByComparingTo("600");
        assertThat(ReligiousRules.charge(null, 5, 2)).isEqualByComparingTo("0");
    }

    @Test
    void aPaymentIsNotMoreThanTheBalance() {
        assertThat(ReligiousRules.payment(new BigDecimal("600"), new BigDecimal("1000"))).isEqualByComparingTo("600");
        assertThatThrownBy(() -> ReligiousRules.payment(new BigDecimal("500"), new BigDecimal("400"))).isInstanceOf(ApiError.class)
                .hasMessageContaining("400");
        assertThatThrownBy(() -> ReligiousRules.payment(BigDecimal.ZERO, new BigDecimal("400"))).isInstanceOf(ApiError.class);
    }

    @Test
    void theTrusteesQuorumAndOutcome() {
        assertThat(ReligiousRules.quorum(3)).isEqualTo(2);
        assertThat(ReligiousRules.quorum(4)).isEqualTo(3);
        assertThat(ReligiousRules.quorum(1)).isEqualTo(1);
        assertThat(ReligiousRules.outcome(2, 0, 3, 2)).isEqualTo(Resolution.Status.APPROVED);
        assertThat(ReligiousRules.outcome(1, 1, 3, 2)).isEqualTo(Resolution.Status.PENDING);
        // two of three against: the quorum can no longer be reached
        assertThat(ReligiousRules.outcome(0, 2, 3, 2)).isEqualTo(Resolution.Status.REJECTED);
        assertThat(ReligiousRules.number("THX", 2026, 4)).isEqualTo("THX-2026-00004");
    }
}
