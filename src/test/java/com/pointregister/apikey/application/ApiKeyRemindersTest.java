package com.pointregister.apikey.application;

import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static com.pointregister.apikey.application.ApiKeyReminders.Reminder.*;
import static org.assertj.core.api.Assertions.assertThat;

class ApiKeyRemindersTest {
    private static final OffsetDateTime NOW = OffsetDateTime.of(2026, 12, 12, 6, 15, 0, 0, ZoneOffset.UTC);

    @Test
    void a_key_is_reminded_14_and_3_days_ahead_then_once_it_expired() {
        assertThat(ApiKeyReminders.due(null, NOW)).isNull();
        assertThat(ApiKeyReminders.due(NOW.plusDays(15), NOW)).isNull();
        assertThat(ApiKeyReminders.due(NOW.plusDays(14), NOW)).isEqualTo(EXPIRES_IN_14_DAYS);
        assertThat(ApiKeyReminders.due(NOW.plusDays(4), NOW)).isEqualTo(EXPIRES_IN_14_DAYS);
        assertThat(ApiKeyReminders.due(NOW.plusDays(3), NOW)).isEqualTo(EXPIRES_IN_3_DAYS);
        assertThat(ApiKeyReminders.due(NOW.plusMinutes(1), NOW)).isEqualTo(EXPIRES_IN_3_DAYS);
        assertThat(ApiKeyReminders.due(NOW, NOW)).isEqualTo(EXPIRED);
        assertThat(ApiKeyReminders.due(NOW.minusDays(6), NOW)).isEqualTo(EXPIRED);
        // long expired: no longer told (the job's window is a week)
        assertThat(ApiKeyReminders.due(NOW.minusDays(7), NOW)).isNull();
    }

    @Test
    void each_reminder_is_sent_once_per_key_and_expiry() {
        UUID id = UUID.randomUUID();
        String a = ApiKeyReminders.onceKey(id, EXPIRES_IN_14_DAYS, NOW);
        assertThat(a).isNotEqualTo(ApiKeyReminders.onceKey(id, EXPIRES_IN_3_DAYS, NOW))
                .isNotEqualTo(ApiKeyReminders.onceKey(id, EXPIRES_IN_14_DAYS, NOW.plusDays(30)))
                .isEqualTo(ApiKeyReminders.onceKey(id, EXPIRES_IN_14_DAYS, NOW));
        assertThat(ApiKeyReminders.type(EXPIRED)).isEqualTo("API_KEY_EXPIRED");
        assertThat(ApiKeyReminders.type(EXPIRES_IN_3_DAYS)).isEqualTo("API_KEY_EXPIRING");
        assertThat(ApiKeyReminders.body(EXPIRED, "SAP sync", "AbCd1234", NOW)).contains("SAP sync", "AbCd1234", "2026-12-12");
    }

    @Test
    void an_active_key_unused_for_90_days_is_idle() {
        assertThat(ApiKeyReminders.idle(true, NOW.minusDays(91), NOW.minusDays(200), NOW)).isTrue();
        assertThat(ApiKeyReminders.idle(true, NOW.minusDays(89), NOW.minusDays(200), NOW)).isFalse();
        // never used: counted from its creation
        assertThat(ApiKeyReminders.idle(true, null, NOW.minusDays(91), NOW)).isTrue();
        assertThat(ApiKeyReminders.idle(true, null, NOW.minusDays(10), NOW)).isFalse();
        // revoked or expired keys are not flagged
        assertThat(ApiKeyReminders.idle(false, NOW.minusDays(300), NOW.minusDays(400), NOW)).isFalse();
    }
}
