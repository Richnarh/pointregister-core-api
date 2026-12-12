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
 * The hardening (V95) adds, once each, also to a demo seeded before it:
 * <ul>
 *     <li>Ridgeview: "Data warehouse" (the new events: asset.updated, movements, stock-takes, depreciation, journal
 *     exports, imports), 2 deliveries at a time, imported assets left out: a stock-take result that succeeded, a
 *     depreciation posting the receiver asked to wait for twice (429 with Retry-After), and a journal export that failed
 *     while the warehouse was down, then sent again by a bulk resend and delivered.</li>
 *     <li>Lakeside Academy: "Parent portal", turned off at once when it answered 410 Gone.</li>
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
        ridgeviewFirst(d);
        warehouse(d);
    }

    private void ridgeviewFirst(DemoContext d) {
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
        if (d == null) return;
        pilotFirst(d);
        portal(d);
    }

    private static final String WAREHOUSE_URL = "https://dw.ridgeview.example/ingest/point-register";
    private static final String PORTAL_URL = "https://portal.lakeside.example/api/asset-events";

    /** Ridgeview's "Data warehouse" endpoint (see the class comment). */
    private void warehouse(DemoContext d) {
        if (endpointExists(d, WAREHOUSE_URL)) return;
        OffsetDateTime now = AppTime.now();
        orgs.inOrganisation(d, () -> {
            UUID dw = endpoint(d, WAREHOUSE_URL, "Data warehouse: counts, depreciation, journals and imports",
                    List.of(WebhookRules.ASSET_UPDATED, WebhookRules.MOVEMENT_APPROVED, WebhookRules.MOVEMENT_DISPATCHED,
                            WebhookRules.MOVEMENT_RECEIVED, WebhookRules.STOCKTAKE_COMPLETED, WebhookRules.DEPRECIATION_POSTED,
                            WebhookRules.JOURNAL_EXPORTED, WebhookRules.IMPORT_COMPLETED), "ACTIVE", null,
                    now.minusDays(14), now.minusHours(2), now.minusMinutes(20), null);
            cs.sql("UPDATE webhook_endpoint SET max_concurrency = 2, include_imported_assets = false WHERE id = :id").param("id", dw).update();
            // a stock-take's result, delivered
            UUID count = event(d, dw, WebhookRules.STOCKTAKE_COMPLETED, now.minusHours(2), "SUCCEEDED", 1, 0, null, 200, null, null);
            attempt(d, count, now.minusHours(2).plusSeconds(3), 200, 240, "{\"ok\":true}", null);
            // November's depreciation: the warehouse was loading and asked to wait, twice; the next try is due
            UUID run = event(d, dw, WebhookRules.DEPRECIATION_POSTED, now.minusMinutes(25), "PENDING", 0, 2, now.plusMinutes(5), 429,
                    "The endpoint answered 429 and asked to wait 600 s (Retry-After).", null);
            attempt(d, run, now.minusMinutes(25).plusSeconds(2), 429, 60, "{\"error\":\"nightly load running\"}",
                    "The endpoint answered 429 and asked to wait 600 s (Retry-After).");
            attempt(d, run, now.minusMinutes(15).plusSeconds(2), 429, 55, "{\"error\":\"nightly load running\"}",
                    "The endpoint answered 429 and asked to wait 600 s (Retry-After).");
            // a journal export that failed while the warehouse was down, then sent again by a bulk resend
            OffsetDateTime down = now.minusDays(5);
            UUID failed = event(d, dw, WebhookRules.JOURNAL_EXPORTED, down, "FAILED", 8, 0, null, 502, "The endpoint answered 502.", null);
            attempt(d, failed, down.plusSeconds(4), 502, 30, "<html><body>Bad Gateway</body></html>", null);
            OffsetDateTime resent = now.minusDays(1);
            UUID again = JavaUtils.genId();
            cs.sql("""
                            INSERT INTO webhook_delivery (id, organisation_id, endpoint_id, event_id, event_type, payload, status, attempts,
                                                          next_attempt_at, last_status_code, delivered_at, redelivery_of, created_at, created_by)
                            SELECT :id, organisation_id, endpoint_id, event_id, event_type, payload, 'SUCCEEDED', 1, NULL, 200, :delivered, :of,
                                   :at, :by
                            FROM webhook_delivery WHERE id = :of""")
                    .param("id", again).param("delivered", resent.plusSeconds(5)).param("of", failed).param("at", resent)
                    .param("by", d.email("owner")).update();
            attempt(d, again, resent.plusSeconds(5), 200, 310, "{\"ok\":true,\"duplicate\":false}", null);
            return null;
        });
    }

    /** Lakeside's "Parent portal": the receiver answered 410 Gone, so it was turned off at once. */
    private void portal(DemoContext d) {
        if (endpointExists(d, PORTAL_URL)) return;
        OffsetDateTime now = AppTime.now();
        orgs.inOrganisation(d, () -> {
            OffsetDateTime gone = now.minusDays(3);
            UUID portal = endpoint(d, PORTAL_URL, "Parent portal (retired by the vendor)", List.of(WebhookRules.ASSET_TRANSFERRED),
                    "DISABLED", "GONE", now.minusDays(60), now.minusDays(4), gone, gone);
            cs.sql("UPDATE webhook_endpoint SET disabled_at = :at WHERE id = :id").param("at", gone).param("id", portal).update();
            UUID last = event(d, portal, WebhookRules.ASSET_TRANSFERRED, gone, "FAILED", 1, 0, null, 410, "The endpoint answered 410 Gone.", null);
            attempt(d, last, gone.plusSeconds(2), 410, 45, "{\"error\":\"this integration was retired\"}", "The endpoint answered 410 Gone.");
            return null;
        });
    }

    private boolean endpointExists(DemoContext d, String url) {
        return Boolean.TRUE.equals(orgs.inOrganisation(d, () -> cs.sql("""
                        SELECT EXISTS (SELECT 1 FROM webhook_endpoint WHERE organisation_id = :org AND url = :url)""")
                .param("org", d.org).param("url", url).scalar(Boolean.class)));
    }

    /** A delivery of a non-asset event, its body the event's sample with this organisation's id. */
    private UUID event(DemoContext d, UUID endpoint, String type, OffsetDateTime at, String status, int attempts, int deferrals,
                       OffsetDateTime next, Integer lastCode, String lastError, OffsetDateTime delivered) {
        UUID id = JavaUtils.genId();
        UUID eventId = JavaUtils.genId();
        Map<String, Object> body = new LinkedHashMap<>(com.pointregister.webhook.application.WebhookEndpointService.catalogue().stream()
                .filter(e -> e.type().equals(type)).findFirst().orElseThrow().sample());
        body.put("id", eventId);
        body.put("sequence", cs.sql("SELECT nextval('webhook_event_seq')").scalar(Long.class));
        body.put("createdAt", at.toString());
        body.put("organisationId", d.org);
        cs.sql("""
                        INSERT INTO webhook_delivery (id, organisation_id, endpoint_id, event_id, event_type, payload, status, attempts, deferrals,
                                                      next_attempt_at, last_status_code, last_error, delivered_at, created_at, created_by)
                        VALUES (:id, :org, :endpoint, :event, :type, CAST(:payload AS jsonb), :status, :attempts, :deferrals, :next, :code,
                                :error, :delivered, :at, 'webhooks')""")
                .param("id", id).param("org", d.org).param("endpoint", endpoint).param("event", eventId).param("type", type)
                .param("payload", JSON.writeValueAsString(body)).param("status", status).param("attempts", attempts)
                .param("deferrals", deferrals).param("next", next).param("code", lastCode).param("error", lastError)
                .param("delivered", delivered).param("at", at).update();
        return id;
    }

    private void pilotFirst(DemoContext d) {
        if (orgs.has(d, "webhook_endpoint")) return;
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
                        SELECT a.id, a.code, a.name, a.status, a.version, a.sector_code, a.category_id, c.name AS category, a.branch_id, b.name AS branch,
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
        asset.put("version", a.get("version"));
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
        body.put("sequence", cs.sql("SELECT nextval('webhook_event_seq')").scalar(Long.class));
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
