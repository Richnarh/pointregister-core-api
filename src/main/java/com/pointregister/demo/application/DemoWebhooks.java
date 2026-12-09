package com.pointregister.demo.application;

import com.pointregister.factory.CrudService;
import com.pointregister.factory.Row;
import com.pointregister.identity.application.SecretBox;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import com.pointregister.webhook.application.WebhookRules;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Outgoing webhooks of the demo (V92), two endpoints per organisation with API keys:
 * <ul>
 *     <li>Ridgeview: "SAP ERP" (asset.created, moved, disposed), healthy, with a dozen deliveries that succeeded and one
 *     disposal that failed after every retry; "Helpdesk" (work_order.closed, asset.transferred), failing since
 *     yesterday, with a delivery waiting for its 4th try.</li>
 *     <li>Lakeside Academy: "School MIS" (asset.created, asset.transferred), healthy; "Old MIS", turned off by hand.</li>
 * </ul>
 * The addresses are under .example, which never resolves: a waiting delivery keeps failing when the worker tries it,
 * as a broken receiver would. The secrets are random and never shown: rotate one in the app to see it. Once (an
 * organisation with an endpoint is left as it is).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoWebhooks {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final DemoOrganisations orgs;
    private final DemoSectorPacks packs;
    private final CrudService cs;
    private final SecretBox secrets;

    DemoWebhooks(DemoOrganisations orgs, DemoSectorPacks packs, CrudService cs, SecretBox secrets) {
        this.orgs = orgs;
        this.packs = packs;
        this.cs = cs;
        this.secrets = secrets;
    }

    void ridgeview(DemoContext d) {
        if (orgs.has(d, "webhook_endpoint")) return;
        OffsetDateTime now = AppTime.now();
        orgs.inOrganisation(d, () -> {
            UUID erp = endpoint(d, "https://erp.ridgeview.example/webhooks/point-register", "SAP ERP: asset master and movements",
                    List.of(WebhookRules.ASSET_CREATED, WebhookRules.ASSET_MOVED, WebhookRules.ASSET_DISPOSED), "ACTIVE", null,
                    now.minusDays(50), now.minusMinutes(12), now.minusDays(20), null);
            List<Row> assets = assets(d, 13);
            for (int i = 0; i < assets.size() - 1; i++) {
                String type = i % 3 == 2 ? WebhookRules.ASSET_MOVED : WebhookRules.ASSET_CREATED;
                delivered(d, erp, type, assets.get(i), now.minusHours(6L + 17L * i));
            }
            if (!assets.isEmpty()) {
                failedEveryTry(d, erp, WebhookRules.ASSET_DISPOSED, assets.getLast(), now.minusDays(20));
            }
            UUID helpdesk = endpoint(d, "https://hooks.helpdesk.example/ridgeview/work-orders", "Helpdesk: closed work orders and new holders",
                    List.of(WebhookRules.WORK_ORDER_CLOSED, WebhookRules.ASSET_TRANSFERRED), "ACTIVE", null,
                    now.minusDays(30), now.minusHours(27), now.minusMinutes(40), now.minusHours(26));
            for (int i = 0; i < Math.min(3, assets.size()); i++) {
                delivered(d, helpdesk, WebhookRules.ASSET_TRANSFERRED, assets.get(i), now.minusDays(2 + i));
            }
            if (!assets.isEmpty()) waiting(d, helpdesk, WebhookRules.ASSET_TRANSFERRED, assets.getFirst(), now.minusHours(1));
            return null;
        });
    }

    void pilots() {
        DemoContext d = packs.pilotOf("EDUCATION");
        if (d == null || orgs.has(d, "webhook_endpoint")) return;
        OffsetDateTime now = AppTime.now();
        orgs.inOrganisation(d, () -> {
            UUID mis = endpoint(d, "https://mis.lakeside.example/webhooks/assets", "School MIS: new devices and who holds them",
                    List.of(WebhookRules.ASSET_CREATED, WebhookRules.ASSET_TRANSFERRED), "ACTIVE", null,
                    now.minusDays(21), now.minusHours(3), null, null);
            List<Row> assets = assets(d, 4);
            for (int i = 0; i < assets.size(); i++) {
                delivered(d, mis, i % 2 == 0 ? WebhookRules.ASSET_CREATED : WebhookRules.ASSET_TRANSFERRED, assets.get(i),
                        now.minusHours(3L + 30L * i));
            }
            endpoint(d, "https://old-mis.lakeside.example/hooks", "Old MIS, replaced in November", List.of(WebhookRules.ASSET_CREATED),
                    "DISABLED", "MANUAL", now.minusDays(120), now.minusDays(25), null, null);
            return null;
        });
    }

    private UUID endpoint(DemoContext d, String url, String description, List<String> events, String status, String reason,
                          OffsetDateTime created, OffsetDateTime lastSuccess, OffsetDateTime lastFailure, OffsetDateTime failingSince) {
        UUID id = JavaUtils.genId();
        cs.sql("""
                        INSERT INTO webhook_endpoint (id, organisation_id, url, description, events, status, disabled_reason, disabled_at,
                                                      secret_encrypted, failing_since, last_success_at, last_failure_at, created_at, created_by)
                        VALUES (:id, :org, :url, :description, CAST(:events AS text[]), :status, :reason, :disabledAt, :secret, :failing,
                                :success, :failure, :created, :by)""")
                .param("id", id).param("org", d.org).param("url", url).param("description", description)
                .param("events", "{" + String.join(",", events) + "}").param("status", status).param("reason", reason)
                .param("disabledAt", reason == null ? null : created.plusDays(95)).param("secret", secrets.encrypt(WebhookRules.newSecret()))
                .param("failing", failingSince).param("success", lastSuccess).param("failure", lastFailure).param("created", created)
                .param("by", d.email("owner")).update();
        return id;
    }

    /** The organisation's newest assets: id, code, name, status, sector, category, branch and location with their names. */
    private List<Row> assets(DemoContext d, int n) {
        return cs.sql("""
                        SELECT a.id, a.code, a.name, a.status, a.sector_code, a.category_id, c.name AS category, a.branch_id, b.name AS branch,
                               a.location_id, l.name AS location
                        FROM asset a JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id
                        LEFT JOIN location l ON l.id = a.location_id
                        WHERE a.organisation_id = :org AND a.deleted_at IS NULL ORDER BY a.created_at DESC, a.id LIMIT :n""")
                .param("org", d.org).param("n", n).rows();
    }

    private String body(DemoContext d, UUID eventId, String type, Row a, OffsetDateTime at) {
        Map<String, Object> asset = new LinkedHashMap<>();
        asset.put("id", a.get("id"));
        asset.put("code", a.getString("code"));
        asset.put("name", a.getString("name"));
        asset.put("status", type.equals(WebhookRules.ASSET_DISPOSED) ? "DISPOSED" : a.getString("status"));
        asset.put("sectorCode", a.getString("sector_code"));
        asset.put("categoryId", a.get("category_id"));
        asset.put("categoryName", a.getString("category"));
        asset.put("branchId", a.get("branch_id"));
        asset.put("branchName", a.getString("branch"));
        asset.put("locationId", a.get("location_id"));
        asset.put("locationName", a.getString("location"));
        Map<String, Object> cause = new LinkedHashMap<>();
        cause.put("ledgerEventId", JavaUtils.genId());
        cause.put("ledgerEventType", switch (type) {
            case WebhookRules.ASSET_CREATED -> "REGISTERED";
            case WebhookRules.ASSET_MOVED -> "MOVED";
            case WebhookRules.ASSET_TRANSFERRED -> "ASSIGNED";
            default -> "DISPOSED";
        });
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", eventId);
        body.put("type", type);
        body.put("createdAt", at.toString());
        body.put("organisationId", d.org);
        body.put("data", Map.of("asset", asset, "cause", cause));
        return JSON.writeValueAsString(body);
    }

    private UUID delivery(DemoContext d, UUID endpoint, String type, Row a, OffsetDateTime at, String status, int attempts,
                          OffsetDateTime next, Integer lastCode, String lastError, OffsetDateTime delivered) {
        UUID id = JavaUtils.genId();
        UUID eventId = JavaUtils.genId();
        cs.sql("""
                        INSERT INTO webhook_delivery (id, organisation_id, endpoint_id, event_id, event_type, payload, status, attempts,
                                                      next_attempt_at, last_status_code, last_error, delivered_at, created_at, created_by)
                        VALUES (:id, :org, :endpoint, :event, :type, CAST(:payload AS jsonb), :status, :attempts, :next, :code, :error,
                                :delivered, :at, 'webhooks')""")
                .param("id", id).param("org", d.org).param("endpoint", endpoint).param("event", eventId).param("type", type)
                .param("payload", body(d, eventId, type, a, at)).param("status", status).param("attempts", attempts).param("next", next)
                .param("code", lastCode).param("error", lastError).param("delivered", delivered).param("at", at).update();
        return id;
    }

    private void attempt(DemoContext d, UUID delivery, OffsetDateTime at, Integer code, int ms, String body, String error) {
        cs.sql("""
                        INSERT INTO webhook_attempt (id, organisation_id, delivery_id, attempted_at, status_code, duration_ms, response_body, error,
                                                     created_at, created_by)
                        VALUES (:id, :org, :delivery, :at, :code, :ms, :body, :error, :at, 'webhooks')""")
                .param("id", JavaUtils.genId()).param("org", d.org).param("delivery", delivery).param("at", at).param("code", code)
                .param("ms", ms).param("body", body).param("error", error).update();
    }

    private void delivered(DemoContext d, UUID endpoint, String type, Row a, OffsetDateTime at) {
        OffsetDateTime sent = at.plusSeconds(4);
        UUID id = delivery(d, endpoint, type, a, at, "SUCCEEDED", 1, null, 200, null, sent);
        attempt(d, id, sent, 200, 180 + (int) (Math.abs(a.get("id").hashCode()) % 400), "{\"received\":true}", null);
    }

    /** Every try answered 500: the 8th left it FAILED. */
    private void failedEveryTry(DemoContext d, UUID endpoint, String type, Row a, OffsetDateTime at) {
        UUID id = delivery(d, endpoint, type, a, at, "FAILED", 8, null, 500, "The endpoint answered 500.", null);
        OffsetDateTime t = at.plusSeconds(5);
        for (int i = 0; i < 8; i++) {
            attempt(d, id, t, 500, 950, "{\"error\":\"asset class DISPOSAL not mapped in SAP\"}", null);
            if (i < WebhookRules.RETRIES.size()) t = t.plus(WebhookRules.RETRIES.get(i));
        }
    }

    /** Three tries so far (no answer, then 503 twice); the 4th is due in 25 minutes. */
    private void waiting(DemoContext d, UUID endpoint, String type, Row a, OffsetDateTime at) {
        OffsetDateTime now = AppTime.now();
        UUID id = delivery(d, endpoint, type, a, at, "PENDING", 3, now.plusMinutes(25), 503, "The endpoint answered 503.", null);
        attempt(d, id, at.plusSeconds(3), null, 10000, null, "No answer within 10 seconds.");
        attempt(d, id, at.plusMinutes(1), 503, 120, "<html><body>Service Unavailable</body></html>", null);
        attempt(d, id, at.plusMinutes(6), 503, 115, "<html><body>Service Unavailable</body></html>", null);
    }
}
