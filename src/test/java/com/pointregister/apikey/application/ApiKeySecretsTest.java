package com.pointregister.apikey.application;

import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApiKeySecretsTest {

    @Test
    void a_key_has_the_live_start_a_prefix_and_a_long_secret() {
        ApiKeySecrets.Generated g = ApiKeySecrets.generate();
        assertThat(g.key()).matches("^pr_live_[A-Za-z0-9]{8}_[A-Za-z0-9]{32}$");
        assertThat(ApiKeySecrets.prefixOf(g.key())).isEqualTo(g.prefix());
        assertThat(ApiKeySecrets.isKey(g.key())).isTrue();
        assertThat(ApiKeySecrets.isKey("eyJhbGciOi...")).isFalse();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 200; i++) assertThat(seen.add(ApiKeySecrets.generate().key())).isTrue();
    }

    @Test
    void malformed_keys_have_no_prefix() {
        assertThat(ApiKeySecrets.prefixOf("pr_live_short_x")).isNull();
        assertThat(ApiKeySecrets.prefixOf("pr_live_abcdefgh_" + "a".repeat(31))).isNull();
        assertThat(ApiKeySecrets.prefixOf("pr_live_abcdefgh_" + "a".repeat(32) + "\n")).isNull();
        assertThat(ApiKeySecrets.prefixOf(null)).isNull();
    }

    @Test
    void only_the_hash_is_compared() {
        String key = ApiKeySecrets.generate().key();
        String hash = ApiKeySecrets.hash(key);
        assertThat(hash).matches("^[0-9a-f]{64}$").doesNotContain(key);
        assertThat(ApiKeySecrets.matches(key, hash)).isTrue();
        assertThat(ApiKeySecrets.matches(ApiKeySecrets.generate().key(), hash)).isFalse();
        assertThat(ApiKeySecrets.matches(key, null)).isFalse();
    }

    @Test
    void a_rotation_keeps_the_prefix() {
        ApiKeySecrets.Generated g = ApiKeySecrets.generate();
        String fresh = ApiKeySecrets.rotate(g.prefix());
        assertThat(ApiKeySecrets.prefixOf(fresh)).isEqualTo(g.prefix());
        assertThat(fresh).isNotEqualTo(g.key());
    }

    @Test
    void address_ranges_are_canonical_and_checked() {
        assertThat(ApiKeySecrets.normaliseIps(List.of("10.1.2.3/8", " 203.0.113.7 ", "203.0.113.7/32", "2001:db8::1/32")))
                .containsExactly("10.0.0.0/8", "203.0.113.7/32", "2001:db8:0:0:0:0:0:0/32");
        assertThat(ApiKeySecrets.normaliseIps(null)).isEmpty();
        for (String bad : List.of("example.com", "10.0.0.0/33", "10.0.0/8", "::1/129", "1.2.3.4/x", "/8")) {
            assertThatThrownBy(() -> ApiKeySecrets.normaliseIps(List.of(bad))).as(bad).isInstanceOf(ApiError.class)
                    .extracting("details").isEqualTo("IP_RANGE_INVALID");
        }
    }

    @Test
    void an_address_is_allowed_inside_a_range_only() {
        List<String> ranges = List.of("10.0.0.0/8", "203.0.113.7/32", "2001:db8:0:0:0:0:0:0/32");
        assertThat(ApiKeySecrets.ipAllowed(ranges, "10.200.3.4")).isTrue();
        assertThat(ApiKeySecrets.ipAllowed(ranges, "203.0.113.7")).isTrue();
        assertThat(ApiKeySecrets.ipAllowed(ranges, "203.0.113.8")).isFalse();
        assertThat(ApiKeySecrets.ipAllowed(ranges, "11.0.0.1")).isFalse();
        assertThat(ApiKeySecrets.ipAllowed(ranges, "2001:db8:ffff::9")).isTrue();
        assertThat(ApiKeySecrets.ipAllowed(ranges, "2001:db9::9")).isFalse();
        assertThat(ApiKeySecrets.ipAllowed(ranges, "not-an-ip")).isFalse();
        assertThat(ApiKeySecrets.ipAllowed(ranges, null)).isFalse();
        assertThat(ApiKeySecrets.ipAllowed(List.of(), "1.2.3.4")).isTrue();
        assertThat(ApiKeySecrets.ipAllowed(List.of("0.0.0.0/0"), "8.8.8.8")).isTrue();
        assertThat(ApiKeySecrets.ipAllowed(List.of("10.0.0.0/12"), "10.15.255.255")).isTrue();
        assertThat(ApiKeySecrets.ipAllowed(List.of("10.0.0.0/12"), "10.16.0.0")).isFalse();
    }

    // ---- the authenticator's checks on a found key

    private static final OffsetDateTime NOW = OffsetDateTime.of(2026, 12, 8, 10, 0, 0, 0, ZoneOffset.UTC);

    private static ApiKeyAuthenticator.Found found(String key, String status, OffsetDateTime expires, List<String> ips,
                                                   String previousKey, OffsetDateTime previousExpires) {
        return new ApiKeyAuthenticator.Found(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "STAFF",
                ApiKeySecrets.hash(key), previousKey == null ? null : ApiKeySecrets.hash(previousKey), previousExpires, status,
                expires, List.of("register:read"), 120, ips);
    }

    @Test
    void a_good_key_becomes_its_service_member() {
        ApiKeySecrets.Generated g = ApiKeySecrets.generate();
        ApiKeyAuthenticator.Found k = found(g.key(), "ACTIVE", null, List.of(), null, null);
        ApiKeyAuthenticator.Outcome o = ApiKeyAuthenticator.decide(k, g.key(), g.prefix(), "1.2.3.4", NOW);
        assertThat(o.refused()).isFalse();
        assertThat(o.context().membershipId()).isEqualTo(k.membershipId());
        assertThat(o.context().userId()).isEqualTo(k.userId());
        assertThat(o.context().role()).isEqualTo("STAFF");
        assertThat(o.context().authTime()).as("a key never passes a recent sign-in check").isNull();
        assertThat(o.context().apiKey().prefix()).isEqualTo(g.prefix());
        assertThat(o.context().apiKey().scopes()).containsExactly("register:read");
        assertThat(o.rateLimit()).isEqualTo(120);
    }

    @Test
    void refusals_in_order() {
        ApiKeySecrets.Generated g = ApiKeySecrets.generate();
        assertThat(ApiKeyAuthenticator.decide(null, g.key(), g.prefix(), null, NOW).code()).isEqualTo("KEY_INVALID");
        // a wrong secret on a revoked key says invalid, never revoked
        ApiKeyAuthenticator.Found revoked = found(g.key(), "REVOKED", null, List.of(), null, null);
        assertThat(ApiKeyAuthenticator.decide(revoked, ApiKeySecrets.rotate(g.prefix()), g.prefix(), null, NOW).code()).isEqualTo("KEY_INVALID");
        assertThat(ApiKeyAuthenticator.decide(revoked, g.key(), g.prefix(), null, NOW).code()).isEqualTo("KEY_REVOKED");
        ApiKeyAuthenticator.Found expired = found(g.key(), "ACTIVE", NOW, List.of(), null, null);
        assertThat(ApiKeyAuthenticator.decide(expired, g.key(), g.prefix(), null, NOW).code()).isEqualTo("KEY_EXPIRED");
        ApiKeyAuthenticator.Found walled = found(g.key(), "ACTIVE", NOW.plusDays(1), List.of("10.0.0.0/8"), null, null);
        ApiKeyAuthenticator.Outcome far = ApiKeyAuthenticator.decide(walled, g.key(), g.prefix(), "8.8.8.8", NOW);
        assertThat(far.code()).isEqualTo("KEY_IP_REFUSED");
        assertThat(far.status().value()).isEqualTo(403);
        assertThat(ApiKeyAuthenticator.decide(walled, g.key(), g.prefix(), "10.0.0.9", NOW).refused()).isFalse();
    }

    @Test
    void the_old_secret_works_only_during_its_grace() {
        ApiKeySecrets.Generated old = ApiKeySecrets.generate();
        String fresh = ApiKeySecrets.rotate(old.prefix());
        ApiKeyAuthenticator.Found inGrace = found(fresh, "ACTIVE", null, List.of(), old.key(), NOW.plusHours(1));
        assertThat(ApiKeyAuthenticator.decide(inGrace, old.key(), old.prefix(), null, NOW).refused()).isFalse();
        assertThat(ApiKeyAuthenticator.decide(inGrace, fresh, old.prefix(), null, NOW).refused()).isFalse();
        ApiKeyAuthenticator.Found over = found(fresh, "ACTIVE", null, List.of(), old.key(), NOW);
        assertThat(ApiKeyAuthenticator.decide(over, old.key(), old.prefix(), null, NOW).code()).isEqualTo("KEY_INVALID");
    }
}
