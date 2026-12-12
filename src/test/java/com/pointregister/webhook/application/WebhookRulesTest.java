package com.pointregister.webhook.application;

import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WebhookRulesTest {
    private static final OffsetDateTime NOW = OffsetDateTime.of(2026, 12, 9, 10, 0, 0, 0, ZoneOffset.UTC);

    @Test
    void signsTheTimestampAndBodyWithHmacSha256() {
        String body = "{\"a\":1}";
        assertThat(WebhookRules.sign("whsec_test", 1700000000L, body))
                .isEqualTo("38877139021993b830af32feea6e18a8da83eb2f6e49ee50bd9e4cf4ca4d3789");
        assertThat(WebhookRules.signatureHeader("whsec_test", null, 1700000000L, body))
                .isEqualTo("t=1700000000,v1=38877139021993b830af32feea6e18a8da83eb2f6e49ee50bd9e4cf4ca4d3789");
        // after a rotation the old secret signs too
        assertThat(WebhookRules.signatureHeader("whsec_test", "whsec_old", 1700000000L, body))
                .isEqualTo("t=1700000000,v1=38877139021993b830af32feea6e18a8da83eb2f6e49ee50bd9e4cf4ca4d3789"
                        + ",v1=b9d801502bb535e960ee9aeee7a294b082bda5089d79c7db610b85116ce6faa6");
    }

    @Test
    void newSecretsAreLongAndDifferent() {
        String a = WebhookRules.newSecret(), b = WebhookRules.newSecret();
        assertThat(a).matches("whsec_[0-9A-Za-z]{32}");
        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void retriesAfter1m5m30m2h6h12h24hThenFails() {
        List<Duration> waits = List.of(Duration.ofMinutes(1), Duration.ofMinutes(5), Duration.ofMinutes(30), Duration.ofHours(2),
                Duration.ofHours(6), Duration.ofHours(12), Duration.ofHours(24));
        for (int i = 0; i < waits.size(); i++) {
            assertThat(WebhookRules.nextAttempt(i + 1, NOW)).isEqualTo(NOW.plus(waits.get(i)));
        }
        assertThat(WebhookRules.nextAttempt(8, NOW)).isNull();
        assertThat(WebhookRules.nextAttempt(0, NOW)).isNull();
    }

    @Test
    void anEndpointFailingThreeDaysIsTurnedOff() {
        assertThat(WebhookRules.failedTooLong(null, NOW)).isFalse();
        assertThat(WebhookRules.failedTooLong(NOW.minusDays(3).plusSeconds(1), NOW)).isFalse();
        assertThat(WebhookRules.failedTooLong(NOW.minusDays(3), NOW)).isTrue();
    }

    @Test
    void any2xxSucceeds() {
        assertThat(WebhookRules.success(200)).isTrue();
        assertThat(WebhookRules.success(204)).isTrue();
        assertThat(WebhookRules.success(299)).isTrue();
        assertThat(WebhookRules.success(301)).isFalse();
        assertThat(WebhookRules.success(500)).isFalse();
    }

    @Test
    void refusesAddressesInsideANetwork() throws Exception {
        for (String a : List.of("127.0.0.1", "10.1.2.3", "172.16.0.1", "172.31.255.255", "192.168.1.1", "169.254.169.254", "0.0.0.0",
                "100.64.0.1", "224.0.0.1", "240.0.0.1", "198.18.0.1", "192.0.0.10", "::1", "::", "fe80::1", "fc00::1", "fd12:3456::1",
                "::ffff:127.0.0.1", "::ffff:169.254.169.254", "64:ff9b::a00:1", "ff02::1")) {
            assertThat(WebhookRules.refused(InetAddress.getByName(a))).as(a).isTrue();
        }
        for (String a : List.of("8.8.8.8", "1.1.1.1", "172.32.0.1", "100.128.0.1", "2606:4700:4700::1111", "::ffff:8.8.8.8")) {
            assertThat(WebhookRules.refused(InetAddress.getByName(a))).as(a).isFalse();
        }
    }

    @Test
    void checksTheUrl() {
        assertThat(WebhookRules.url("https://erp.example.com/hooks?x=1", false).toString()).isEqualTo("https://erp.example.com/hooks?x=1");
        assertThat(WebhookRules.url("http://localhost:8080/hooks", true).getHost()).isEqualTo("localhost");
        assertThat(WebhookRules.url("http://127.0.0.1:8080/hooks", true).getHost()).isEqualTo("127.0.0.1");
        for (String bad : List.of("http://erp.example.com/hooks", "ftp://erp.example.com", "https://user:pw@erp.example.com/",
                "https://erp.example.com/#x", "https://127.0.0.1/", "https://169.254.169.254/latest/meta-data", "https://[::1]/",
                "https://10.0.0.5/", "https://localhost/", "http://localhost:8080/", "not a url", "")) {
            assertThatThrownBy(() -> WebhookRules.url(bad, false)).as(bad).isInstanceOf(ApiError.class)
                    .extracting("details").isEqualTo("URL_INVALID");
        }
        // even on a developer's machine only localhost may be plain http
        assertThatThrownBy(() -> WebhookRules.url("http://erp.example.com/", true)).isInstanceOf(ApiError.class);
    }

    @Test
    void ledgerEventsBecomeWebhookEvents() {
        assertThat(WebhookRules.eventsOf("REGISTERED", Set.of())).containsExactly(WebhookRules.ASSET_CREATED);
        assertThat(WebhookRules.eventsOf("TRANSFERRED_IN", Set.of())).containsExactly(WebhookRules.ASSET_CREATED);
        assertThat(WebhookRules.eventsOf("DISPOSED", Set.of("status", "locationId"))).containsExactly(WebhookRules.ASSET_DISPOSED);
        assertThat(WebhookRules.eventsOf("TRANSFERRED_OUT", Set.of())).containsExactly(WebhookRules.ASSET_TRANSFERRED);
        assertThat(WebhookRules.eventsOf("MOVEMENT_RECEIVED", Set.of("branchId", "custodianMembershipId")))
                .containsExactly(WebhookRules.ASSET_MOVED, WebhookRules.ASSET_TRANSFERRED);
        assertThat(WebhookRules.eventsOf("UPDATED", Set.of("locationId"))).containsExactly(WebhookRules.ASSET_MOVED);
        // status, condition, cost, category, name and custom fields are asset.updated; a move stays asset.moved
        assertThat(WebhookRules.eventsOf("CONDITION_CHANGED", Set.of("currentCondition"))).containsExactly(WebhookRules.ASSET_UPDATED);
        assertThat(WebhookRules.eventsOf("UPDATED", Set.of("attributes.serialNumber", "locationId")))
                .containsExactly(WebhookRules.ASSET_UPDATED, WebhookRules.ASSET_MOVED);
        assertThat(WebhookRules.eventsOf("UPDATED", Set.of("description", "supplier"))).isEmpty();
        assertThat(WebhookRules.eventsOf("STATUS_CHANGED", Set.of("status"))).containsExactly(WebhookRules.ASSET_UPDATED);
        assertThat(WebhookRules.eventsOf("VALUE_ADJUSTED", Set.of("acquisitionCost"))).containsExactly(WebhookRules.ASSET_UPDATED);
        assertThat(WebhookRules.eventsOf(null, Set.of())).isEmpty();
    }

    @Test
    void eventsAreKnownAndOrdered() {
        assertThat(WebhookRules.events(List.of("work_order.closed", " Asset.Created ", "asset.created")))
                .containsExactly(WebhookRules.ASSET_CREATED, WebhookRules.WORK_ORDER_CLOSED);
        assertThatThrownBy(() -> WebhookRules.events(List.of())).extracting("details").isEqualTo("EVENTS_INVALID");
        assertThatThrownBy(() -> WebhookRules.events(List.of("asset.exploded"))).extracting("details").isEqualTo("EVENTS_INVALID");
        // the test event is sent by the test button, never asked for
        assertThatThrownBy(() -> WebhookRules.events(List.of(WebhookRules.TEST))).extracting("details").isEqualTo("EVENTS_INVALID");
    }

    @Test
    void keepsTheFirst2KbOfAnAnswer() {
        assertThat(WebhookRules.excerpt("x".repeat(5000))).hasSize(2048);
        assertThat(WebhookRules.excerpt("")).isNull();
        assertThat(WebhookRules.error("e".repeat(900))).hasSize(500);
        // PostgreSQL text refuses NUL: a binary answer is kept without it
        assertThat(WebhookRules.excerpt("ok"+"\u0000"+"\u0001done\n")).isEqualTo("okdone\n");
    }

    @Test
    void waitsAsTheReceiverAsksWithinLimits() {
        java.time.OffsetDateTime now = java.time.OffsetDateTime.parse("2026-12-12T10:00:00Z");
        assertThat(WebhookRules.deferral(429, "120", 0, now)).isEqualTo(java.time.Duration.ofSeconds(120));
        assertThat(WebhookRules.deferral(503, "120", 4, now)).isEqualTo(java.time.Duration.ofSeconds(120));
        // clamped to 30 seconds .. 24 hours
        assertThat(WebhookRules.deferral(429, "1", 0, now)).isEqualTo(java.time.Duration.ofSeconds(30));
        assertThat(WebhookRules.deferral(429, "999999", 0, now)).isEqualTo(java.time.Duration.ofHours(24));
        // an HTTP date
        assertThat(WebhookRules.deferral(503, "Sat, 12 Dec 2026 10:05:00 GMT", 0, now)).isEqualTo(java.time.Duration.ofMinutes(5));
        // the 6th time, without Retry-After, unreadable, or another status: the retry schedule
        assertThat(WebhookRules.deferral(429, "120", 5, now)).isNull();
        assertThat(WebhookRules.deferral(429, null, 0, now)).isNull();
        assertThat(WebhookRules.deferral(429, "soon", 0, now)).isNull();
        assertThat(WebhookRules.deferral(500, "120", 0, now)).isNull();
        assertThat(WebhookRules.deferral(null, "120", 0, now)).isNull();
    }

    @Test
    void clientErrorsTurnAnEndpointOffAfter24Hours() {
        java.time.OffsetDateTime now = java.time.OffsetDateTime.parse("2026-12-12T10:00:00Z");
        assertThat(List.of(400, 401, 403, 404, 405, 413, 422)).allMatch(WebhookRules::clientError);
        assertThat(WebhookRules.clientError(410)).isFalse();
        assertThat(WebhookRules.clientError(429)).isFalse();
        assertThat(WebhookRules.clientError(500)).isFalse();
        assertThat(WebhookRules.clientError(null)).isFalse();
        assertThat(WebhookRules.clientErrorsTooLong(now.minusHours(23), now)).isFalse();
        assertThat(WebhookRules.clientErrorsTooLong(now.minusHours(24), now)).isTrue();
        assertThat(WebhookRules.clientErrorsTooLong(null, now)).isFalse();
    }

    @Test
    void everyEventHasADescriptionAndASampleWithItsSequence() {
        assertThat(WebhookRules.EVENT_ORDER).hasSize(15).doesNotHaveDuplicates();
        assertThat(WebhookRules.EVENTS.keySet()).containsExactlyInAnyOrderElementsOf(WebhookRules.EVENT_ORDER);
        for (String type : WebhookRules.EVENT_ORDER) {
            var sample = WebhookSamples.of(type);
            assertThat(sample).containsEntry("type", type).containsKeys("id", "sequence", "createdAt", "organisationId", "data");
            assertThat((java.util.Map<?, ?>) sample.get("data")).isNotEmpty();
        }
        // an asset event carries the asset's version, for receivers to drop an older one that arrives late
        java.util.Map<?, ?> data = (java.util.Map<?, ?>) WebhookSamples.of(WebhookRules.ASSET_UPDATED).get("data");
        assertThat(((java.util.Map<?, ?>) data.get("asset")).containsKey("version")).isTrue();
    }

    @Test
    void timelineStepsRaiseTheirEvents() {
        assertThat(MovementWebhooks.eventOf("APPROVED")).isEqualTo(WebhookRules.MOVEMENT_APPROVED);
        assertThat(MovementWebhooks.eventOf("DISPATCHED")).isEqualTo(WebhookRules.MOVEMENT_DISPATCHED);
        assertThat(MovementWebhooks.eventOf("RECEIVED")).isEqualTo(WebhookRules.MOVEMENT_RECEIVED);
        assertThat(MovementWebhooks.eventOf("RETURNED")).isEqualTo(WebhookRules.MOVEMENT_RECEIVED);
        assertThat(MovementWebhooks.eventOf("APPROVAL_GIVEN")).isNull();
        assertThat(MovementWebhooks.eventOf(null)).isNull();
        assertThat(WorkOrderWebhooks.eventOf("CREATED")).isEqualTo(WebhookRules.WORK_ORDER_CREATED);
        assertThat(WorkOrderWebhooks.eventOf("CLOSED")).isEqualTo(WebhookRules.WORK_ORDER_CLOSED);
        assertThat(WorkOrderWebhooks.eventOf("COMPLETED")).isNull();
    }

    @Test
    void anImportMarksItsEventsAndPutsTheSourceBack() {
        assertThat(WebhookOutbox.source()).isNull();
        String inside = WebhookOutbox.withSource(WebhookOutbox.IMPORT, WebhookOutbox::source);
        assertThat(inside).isEqualTo("IMPORT");
        assertThat(WebhookOutbox.source()).isNull();
    }
}
