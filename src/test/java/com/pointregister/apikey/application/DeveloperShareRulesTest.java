package com.pointregister.apikey.application;

import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeveloperShareRulesTest {

    @Test
    void a_label_and_a_lifetime_are_checked() {
        assertThat(DeveloperShareRules.label("  Sage contractor ")).isEqualTo("Sage contractor");
        for (String bad : new String[]{null, " ", "x".repeat(81), "tab\there"}) {
            assertThatThrownBy(() -> DeveloperShareRules.label(bad)).isInstanceOfSatisfying(ApiError.class,
                    e -> assertThat(e.getDetails()).isEqualTo("LABEL_INVALID"));
        }
        assertThat(DeveloperShareRules.days(null)).isEqualTo(7);
        assertThat(DeveloperShareRules.days(1)).isEqualTo(1);
        assertThat(DeveloperShareRules.days(30)).isEqualTo(30);
        for (int bad : new int[]{0, 31, -1}) {
            assertThatThrownBy(() -> DeveloperShareRules.days(bad)).isInstanceOfSatisfying(ApiError.class,
                    e -> assertThat(e.getDetails()).isEqualTo("EXPIRY_INVALID"));
        }
    }

    @Test
    void a_token_is_32_random_characters_and_only_its_hash_is_kept() {
        String a = DeveloperShareRules.newToken();
        String b = DeveloperShareRules.newToken();
        assertThat(a).hasSize(32).isNotEqualTo(b);
        assertThat(DeveloperShareRules.looksLikeToken(a)).isTrue();
        assertThat(DeveloperShareRules.looksLikeToken("no-such-token")).isFalse();
        assertThat(DeveloperShareRules.looksLikeToken(null)).isFalse();
        assertThat(DeveloperShareRules.hash(a)).hasSize(64).isEqualTo(DeveloperShareRules.hash(a)).isNotEqualTo(DeveloperShareRules.hash(b));
    }

    @Test
    void a_link_is_live_until_it_expires_or_is_revoked() {
        OffsetDateTime now = OffsetDateTime.parse("2026-12-12T10:00:00Z");
        assertThat(DeveloperShareRules.state(now.plusDays(1), null, now)).isEqualTo(DeveloperShareRules.State.ACTIVE);
        assertThat(DeveloperShareRules.state(now, null, now)).isEqualTo(DeveloperShareRules.State.EXPIRED);
        assertThat(DeveloperShareRules.state(now.plusDays(1), now.minusHours(1), now)).isEqualTo(DeveloperShareRules.State.REVOKED);
    }
}
