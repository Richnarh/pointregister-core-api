package com.pointregister.privacy.application;

import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DataRequestRulesTest {
    static final OffsetDateTime NOW = OffsetDateTime.of(2027, 3, 1, 9, 0, 0, 0, ZoneOffset.UTC);

    @Test
    void fortyDaysToAnswerAndTwentyOneForAnObjection() {
        assertThat(DataRequestRules.dueAt("ACCESS", NOW)).isEqualTo(NOW.plusDays(40));
        assertThat(DataRequestRules.dueAt("OBJECTION", NOW)).isEqualTo(NOW.plusDays(21));
    }

    @Test
    void remindersAtSevenDaysTwoDaysAndOverdue() {
        assertThat(DataRequestRules.due(NOW.plusDays(8), NOW)).isNull();
        assertThat(DataRequestRules.due(NOW.plusDays(7), NOW)).isEqualTo(DataRequestRules.Reminder.DUE_IN_7_DAYS);
        assertThat(DataRequestRules.due(NOW.plusDays(2), NOW)).isEqualTo(DataRequestRules.Reminder.DUE_IN_2_DAYS);
        assertThat(DataRequestRules.due(NOW, NOW)).isEqualTo(DataRequestRules.Reminder.OVERDUE);
        assertThat(DataRequestRules.type(DataRequestRules.Reminder.OVERDUE)).isEqualTo("DATA_REQUEST_OVERDUE");
        assertThat(DataRequestRules.daysLeft(NOW.minusHours(1), NOW)).isEqualTo(-1);
    }

    @Test
    void closingNeedsAnOutcomeAndIsFinal() {
        assertThat(DataRequestRules.transition("OPEN", "in_progress", null)).isEqualTo("IN_PROGRESS");
        assertThat(DataRequestRules.transition("OPEN", null, null)).isEqualTo("OPEN");
        assertThat(DataRequestRules.transition("IN_PROGRESS", "DONE", "Sent a copy")).isEqualTo("DONE");
        assertCode(() -> DataRequestRules.transition("OPEN", "DONE", " "), "OUTCOME_REQUIRED");
        assertCode(() -> DataRequestRules.transition("DONE", "IN_PROGRESS", "x"), "DATA_REQUEST_CLOSED");
        assertCode(() -> DataRequestRules.transition("IN_PROGRESS", "OPEN", null), "STATUS_INVALID");
        assertCode(() -> DataRequestRules.transition("OPEN", "LOST", null), "STATUS_INVALID");
    }

    static void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiError.class, e -> assertThat(e.getDetails()).isEqualTo(code));
    }
}
