package com.pointregister.webhook.application;

import com.pointregister.audit.application.AuditService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.identity.application.SecretBox;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import com.pointregister.utils.RequestContext;
import com.pointregister.webhook.domain.WebhookDelivery;
import com.pointregister.webhook.domain.WebhookEndpoint;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * An organisation's webhook endpoints ({@code /webhook-endpoints}) and their deliveries ({@code /webhook-deliveries}),
 * for those with WEBHOOK_MANAGE. Another organisation's endpoint or delivery answers 404 (row-level security).
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class WebhookEndpointService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final int MAX_ENDPOINTS = 20;

    private final CrudService cs;
    private final SecretBox secrets;
    private final AuditService audit;
    private final boolean localDev;

    public WebhookEndpointService(CrudService cs, SecretBox secrets, AuditService audit, Environment env) {
        this.cs = cs;
        this.secrets = secrets;
        this.audit = audit;
        // http to localhost only on a developer's machine
        this.localDev = env.acceptsProfiles(Profiles.of("local"));
    }

    /**
     * {@code events}: see {@code GET /webhook-endpoints/events}. {@code maxConcurrency}: deliveries sent to it at once,
     * 1 to 10 (4 when left out on create). {@code includeImportedAssets}: asset.created for the assets an import
     * registers (false when left out on create; import.completed is sent either way). Left out on a change: kept.
     */
    public record EndpointRequest(String url, String description, List<String> events, List<UUID> branchIds, List<String> sectorCodes,
                                  Integer maxConcurrency, Boolean includeImportedAssets, Long version) {
        public EndpointRequest(String url, String description, List<String> events, List<UUID> branchIds, List<String> sectorCodes,
                               Long version) {
            this(url, description, events, branchIds, sectorCodes, null, null, version);
        }
    }

    /**
     * A bulk resend: the FAILED deliveries created since {@code since} (30 days back at most), of {@code eventTypes} when
     * given. {@code dryRun}: only count them.
     */
    public record RedeliverFailed(OffsetDateTime since, List<String> eventTypes, Boolean dryRun) {
    }

    /** {@code matching}: failed deliveries in range not yet sent again; {@code queued}: new deliveries made (10,000 at most). */
    public record BulkResend(long matching, long queued) {
    }

    /**
     * {@code failingSince}: every try since then has failed (3 days of it turns the endpoint off); {@code previousSecretUntil}:
     * after a rotation, until when the old secret also signs.
     */
    public record EndpointView(UUID id, String url, String description, List<String> events, List<UUID> branchIds, List<String> sectorCodes,
                               WebhookEndpoint.Status status, String disabledReason, OffsetDateTime disabledAt, OffsetDateTime lastSuccessAt,
                               OffsetDateTime lastFailureAt, OffsetDateTime failingSince, OffsetDateTime previousSecretUntil,
                               long pending, long failed, int maxConcurrency, boolean includeImportedAssets,
                               OffsetDateTime clientErrorsSince, long version, OffsetDateTime createdAt) {
    }

    /** The endpoint and its signing secret: shown this once (on create and on rotation). */
    public record WithSecret(EndpointView endpoint, String secret) {
    }

    public record EventType(String type, String description, Map<String, Object> sample) {
    }

    /** {@code deferrals}: times the receiver asked to wait; {@code redeliveryOf}: the failed delivery a bulk resend sent again. */
    public record DeliveryView(UUID id, UUID endpointId, UUID eventId, String eventType, WebhookDelivery.Status status, int attempts,
                               int deferrals, OffsetDateTime nextAttemptAt, Integer lastStatusCode, String lastError,
                               OffsetDateTime deliveredAt, UUID redeliveryOf, OffsetDateTime createdAt, long version) {
    }

    public record AttemptView(UUID id, OffsetDateTime attemptedAt, Integer statusCode, int durationMs, String responseBody, String error) {
    }

    public record DeliveryDetail(DeliveryView delivery, String url, JsonNode payload, List<AttemptView> attempts) {
    }

    private com.pointregister.billing.application.BillingGuard billing;

    /** The plan's limits (402 PLAN_LIMIT past the plan's number of endpoints); absent in unit tests built by hand. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setBilling(com.pointregister.billing.application.BillingGuard billing) {
        this.billing = billing;
    }

    // ---- endpoints

    /** The endpoints, newest first, each with its deliveries waiting and failed. */
    public List<EndpointView> list() {
        return WebhookEndpoint.query(cs.getEm()).whereIsNull(WebhookEndpoint._deletedAt).orderByDesc(WebhookEndpoint._createdAt).list()
                .stream().map(this::view).toList();
    }

    public EndpointView get(UUID id) {
        return view(endpoint(id));
    }

    /** 400 {@code URL_INVALID}, {@code EVENTS_INVALID}, {@code DESCRIPTION_TOO_LONG}, {@code TOO_MANY_ENDPOINTS}; 404 {@code BRANCH_NOT_FOUND}, {@code SECTOR_NOT_FOUND}. */
    @Transactional(noRollbackFor = ApiError.class)
    public WithSecret create(EndpointRequest in) {
        RequestContext ctx = requirePerson();
        EndpointRequest r = in == null ? new EndpointRequest(null, null, null, null, null, null) : in;
        // the plan's number of endpoints (it locks the organisation's count for this transaction), then our own cap
        if (billing != null) billing.requireWebhookEndpointRoom(ctx.organisationId());
        long count = WebhookEndpoint.query(cs.getEm()).whereIsNull(WebhookEndpoint._deletedAt).count();
        if (count >= MAX_ENDPOINTS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "An organisation keeps at most " + MAX_ENDPOINTS + " webhook endpoints.", "TOO_MANY_ENDPOINTS");
        }
        WebhookEndpoint e = new WebhookEndpoint();
        e.ensureId();
        e.setOrganisationId(ctx.organisationId());
        e.setUrl(WebhookRules.url(r.url(), localDev).toString());
        e.setDescription(description(r.description()));
        e.setEvents(WebhookRules.events(r.events()).toArray(String[]::new));
        e.setBranchIds(branches(r.branchIds()));
        e.setSectorCodes(sectors(r.sectorCodes()));
        e.setMaxConcurrency(r.maxConcurrency() == null ? 4 : maxConcurrency(r.maxConcurrency()));
        e.setIncludeImportedAssets(Boolean.TRUE.equals(r.includeImportedAssets()));
        e.setStatus(WebhookEndpoint.Status.ACTIVE);
        String secret = WebhookRules.newSecret();
        e.setSecretEncrypted(secrets.encrypt(secret));
        cs.save(e);
        cs.flush();
        return new WithSecret(view(e), secret);
    }

    /** What is sent changes; the rest stays. 404 {@code ENDPOINT_NOT_FOUND}; 409 {@code VERSION_CONFLICT}. */
    @Transactional(noRollbackFor = ApiError.class)
    public EndpointView update(UUID id, EndpointRequest in) {
        WebhookEndpoint e = endpoint(id);
        requirePerson();
        EndpointRequest r = in == null ? new EndpointRequest(null, null, null, null, null, null) : in;
        requireVersion(e, r.version());
        if (r.url() != null) e.setUrl(WebhookRules.url(r.url(), localDev).toString());
        if (r.description() != null) e.setDescription(description(r.description()));
        if (r.events() != null) e.setEvents(WebhookRules.events(r.events()).toArray(String[]::new));
        if (r.branchIds() != null) e.setBranchIds(branches(r.branchIds()));
        if (r.sectorCodes() != null) e.setSectorCodes(sectors(r.sectorCodes()));
        if (r.maxConcurrency() != null) e.setMaxConcurrency(maxConcurrency(r.maxConcurrency()));
        if (r.includeImportedAssets() != null) e.setIncludeImportedAssets(r.includeImportedAssets());
        cs.save(e);
        cs.flush();
        return view(e);
    }

    /** Removes the endpoint; its deliveries still waiting end FAILED. */
    @Transactional(noRollbackFor = ApiError.class)
    public void delete(UUID id, Long version) {
        WebhookEndpoint e = endpoint(id);
        requirePerson();
        requireVersion(e, version);
        e.setDeletedAt(AppTime.now());
        cs.save(e);
        cs.flush();
        cs.sql("""
                        UPDATE webhook_delivery SET status = 'FAILED', next_attempt_at = NULL, last_error = 'The endpoint was removed.',
                            version = version + 1, updated_at = now()
                        WHERE endpoint_id = :id AND status = 'PENDING'""").param("id", e.getId()).update();
    }

    /** Back on: what waits is tried again from now, and the failing clock restarts. */
    @Transactional(noRollbackFor = ApiError.class)
    public EndpointView enable(UUID id, Long version) {
        WebhookEndpoint e = endpoint(id);
        requirePerson();
        requireVersion(e, version);
        if (e.getStatus() != WebhookEndpoint.Status.ACTIVE) {
            e.setStatus(WebhookEndpoint.Status.ACTIVE);
            e.setDisabledReason(null);
            e.setDisabledAt(null);
            e.setFailingSince(null);
            e.setClientErrorsSince(null);
            cs.save(e);
            cs.flush();
            cs.sql("""
                            UPDATE webhook_delivery SET next_attempt_at = now(), version = version + 1, updated_at = now()
                            WHERE endpoint_id = :id AND status = 'PENDING' AND next_attempt_at > now() + interval '2 minutes'""")
                    .param("id", e.getId()).update();
        }
        return view(e);
    }

    /** Off: no new deliveries are made for it, and those waiting wait (enabling sends them). */
    @Transactional(noRollbackFor = ApiError.class)
    public EndpointView disable(UUID id, Long version) {
        WebhookEndpoint e = endpoint(id);
        requirePerson();
        requireVersion(e, version);
        if (e.getStatus() != WebhookEndpoint.Status.DISABLED) {
            e.setStatus(WebhookEndpoint.Status.DISABLED);
            e.setDisabledReason("MANUAL");
            e.setDisabledAt(AppTime.now());
            cs.save(e);
            cs.flush();
        }
        return view(e);
    }

    /** A new signing secret, shown once; the old one also signs for 24 hours, so the receiver can switch over. */
    @Transactional(noRollbackFor = ApiError.class)
    public WithSecret rotateSecret(UUID id, Long version) {
        WebhookEndpoint e = endpoint(id);
        RequestContext ctx = requirePerson();
        requireVersion(e, version);
        String secret = WebhookRules.newSecret();
        e.setPreviousSecret(e.getSecretEncrypted());
        e.setPreviousExpiresAt(AppTime.now().plusHours(24));
        e.setSecretEncrypted(secrets.encrypt(secret));
        cs.save(e);
        cs.flush();
        // the listener ignores the secrets: the rotation itself is recorded here
        audit.record(ctx.organisationId(), ctx.userId(), "WEBHOOK_SECRET_ROTATED", "webhook_endpoint", e.getId(),
                Map.of("url", e.getUrl()));
        return new WithSecret(view(e), secret);
    }

    /** A webhook.test event to the endpoint, sent within seconds (whether it is on or off); follow it in the delivery. */
    @Transactional(noRollbackFor = ApiError.class)
    public DeliveryView test(UUID id) {
        WebhookEndpoint e = endpoint(id);
        requirePerson();
        UUID eventId = JavaUtils.genId();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", eventId);
        body.put("type", WebhookRules.TEST);
        body.put("sequence", cs.sql("SELECT nextval('webhook_event_seq')").scalar(Long.class));
        body.put("createdAt", AppTime.now().toString());
        body.put("organisationId", e.getOrganisationId());
        body.put("data", Map.of("endpointId", e.getId(), "message", "A test event from Point Register."));
        WebhookDelivery d = new WebhookDelivery();
        d.ensureId();
        d.setOrganisationId(e.getOrganisationId());
        d.setEndpointId(e.getId());
        d.setEventId(eventId);
        d.setEventType(WebhookRules.TEST);
        d.setPayload(JSON.writeValueAsString(body));
        d.setStatus(WebhookDelivery.Status.PENDING);
        d.setNextAttemptAt(AppTime.now());
        cs.save(d);
        cs.flush();
        return view(d);
    }

    /** The events an endpoint can ask for, each with a sample body. */
    public List<EventType> events() {
        return catalogue();
    }

    /**
     * Every event with its description and a sample body, the same for every organisation (no organisation data): the
     * event list, the developer docs page and its shared copy.
     */
    public static List<EventType> catalogue() {
        List<EventType> out = new ArrayList<>();
        for (String type : WebhookRules.EVENT_ORDER) out.add(new EventType(type, WebhookRules.EVENTS.get(type), sample(type)));
        return out;
    }

    // ---- deliveries

    /** The endpoint's deliveries, newest first: {@code status}, {@code event}, {@code from}/{@code to} inclusive days (UTC). */
    public PagedResult<DeliveryView> deliveries(UUID endpointId, Pageable pageable, WebhookDelivery.Status status, String event,
                                                LocalDate from, LocalDate to) {
        WebhookEndpoint e = endpoint(endpointId);
        StringBuilder sql = new StringBuilder("""
                SELECT id, endpoint_id, event_id, event_type, status, attempts, deferrals, next_attempt_at, last_status_code, last_error,
                       delivered_at, redelivery_of, created_at, version
                FROM webhook_delivery WHERE organisation_id = :org AND endpoint_id = :endpoint""");
        Map<String, Object> p = new HashMap<>();
        p.put("org", e.getOrganisationId());
        p.put("endpoint", e.getId());
        if (status != null) {
            sql.append(" AND status = :status");
            p.put("status", status.name());
        }
        if (event != null && !event.isBlank()) {
            sql.append(" AND event_type = :event");
            p.put("event", event.strip().toLowerCase(Locale.ROOT));
        }
        if (from != null) {
            sql.append(" AND created_at >= :from");
            p.put("from", from.atStartOfDay().atOffset(ZoneOffset.UTC));
        }
        if (to != null) {
            sql.append(" AND created_at < :to");
            p.put("to", to.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC));
        }
        sql.append(" ORDER BY created_at DESC, id DESC");
        return Pagination.nativePage(cs.sql(sql.toString()).params(p), pageable, r -> new DeliveryView((UUID) r.get("id"),
                (UUID) r.get("endpoint_id"), (UUID) r.get("event_id"), r.getString("event_type"),
                WebhookDelivery.Status.valueOf(r.getString("status")), r.intValue("attempts"), r.intValue("deferrals"),
                r.getOffsetDateTime("next_attempt_at"), r.get("last_status_code") == null ? null : r.intValue("last_status_code"),
                r.getString("last_error"), r.getOffsetDateTime("delivered_at"), (UUID) r.get("redelivery_of"), r.getOffsetDateTime("created_at"),
                r.longValue("version")));
    }

    /** A delivery with its body and every try, the latest first. 404 {@code DELIVERY_NOT_FOUND}. */
    public DeliveryDetail delivery(UUID id) {
        WebhookDelivery d = deliveryEntity(id);
        WebhookEndpoint e = cs.getEm().find(WebhookEndpoint.class, d.getEndpointId());
        List<AttemptView> attempts = cs.sql("""
                        SELECT id, attempted_at, status_code, duration_ms, response_body, error FROM webhook_attempt
                        WHERE delivery_id = :id ORDER BY attempted_at DESC, id DESC LIMIT 50""").param("id", d.getId())
                .list(r -> new AttemptView((UUID) r.get("id"), r.getOffsetDateTime("attempted_at"),
                        r.get("status_code") == null ? null : r.intValue("status_code"), r.intValue("duration_ms"),
                        r.getString("response_body"), r.getString("error")));
        return new DeliveryDetail(view(d), e == null ? null : e.getUrl(), JSON.readTree(d.getPayload()), attempts);
    }

    /** Sends it again from the start of the retry schedule, whatever became of it. 409 {@code ENDPOINT_REMOVED}. */
    @Transactional(noRollbackFor = ApiError.class)
    public DeliveryView redeliver(UUID id) {
        WebhookDelivery d = deliveryEntity(id);
        requirePerson();
        WebhookEndpoint e = cs.getEm().find(WebhookEndpoint.class, d.getEndpointId());
        if (e == null || e.getDeletedAt() != null) {
            throw new ApiError(HttpStatus.CONFLICT, "The endpoint was removed.", "ENDPOINT_REMOVED");
        }
        // one being sent now (leased) or due within the lease is left to its try
        if (d.getStatus() == WebhookDelivery.Status.PENDING && d.getNextAttemptAt() != null
                && !d.getNextAttemptAt().isAfter(AppTime.now().plusMinutes(2))) {
            return view(d);
        }
        d.setStatus(WebhookDelivery.Status.PENDING);
        d.setAttempts(0);
        d.setDeferrals(0);
        d.setNextAttemptAt(AppTime.now());
        d.setLastError(null);
        cs.save(d);
        cs.flush();
        return view(d);
    }

    /** How far back a bulk resend reaches, and how many deliveries it makes at most. */
    static final int RESEND_DAYS = 30;
    static final int RESEND_MAX = 10_000;

    /**
     * Sends again every FAILED delivery of the endpoint created since {@code since} (of the event types given), each as
     * a new delivery with the same event id and body, so receivers can drop what they already have. A delivery already
     * sent again is left out, so a second resend does not double up. Deliveries to an endpoint that is off wait until it
     * is on. 404 {@code ENDPOINT_NOT_FOUND}; 400 {@code SINCE_REQUIRED}, {@code SINCE_INVALID} (more than 30 days back,
     * or ahead), {@code EVENTS_INVALID}.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public BulkResend redeliverFailed(UUID id, RedeliverFailed in) {
        WebhookEndpoint e = endpoint(id);
        RequestContext ctx = requirePerson();
        OffsetDateTime now = AppTime.now();
        if (in == null || in.since() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the time to resend from.", "SINCE_REQUIRED");
        if (in.since().isBefore(now.minusDays(RESEND_DAYS)) || in.since().isAfter(now)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Resend from a time in the last " + RESEND_DAYS + " days.", "SINCE_INVALID");
        }
        List<String> types = in.eventTypes() == null || in.eventTypes().isEmpty() ? null : WebhookRules.events(in.eventTypes());
        String match = """
                FROM webhook_delivery d
                WHERE d.organisation_id = :org AND d.endpoint_id = :endpoint AND d.status = 'FAILED' AND d.created_at >= :since
                  AND d.event_type <> 'webhook.test'
                  AND (CAST(:types AS text) IS NULL OR d.event_type = ANY (string_to_array(CAST(:types AS text), ',')))
                  AND NOT EXISTS (SELECT 1 FROM webhook_delivery x WHERE x.redelivery_of = d.id)
                """;
        String typesParam = types == null ? null : String.join(",", types);
        Long matching = cs.sql("SELECT count(*) " + match).param("org", e.getOrganisationId()).param("endpoint", e.getId())
                .param("since", in.since()).param("types", typesParam).scalar(Long.class);
        long m = matching == null ? 0 : matching;
        if (Boolean.TRUE.equals(in.dryRun()) || m == 0) return new BulkResend(m, 0);
        int queued = cs.sql("""
                        INSERT INTO webhook_delivery (id, organisation_id, endpoint_id, event_id, event_type, payload, status, attempts,
                                                      next_attempt_at, redelivery_of, created_at, created_by)
                        SELECT gen_random_uuid(), d.organisation_id, d.endpoint_id, d.event_id, d.event_type, d.payload, 'PENDING', 0,
                               now(), d.id, now(), :by
                        """ + match + " ORDER BY d.created_at, d.id LIMIT " + RESEND_MAX
                        + " ON CONFLICT (redelivery_of) WHERE redelivery_of IS NOT NULL DO NOTHING")
                .param("org", e.getOrganisationId()).param("endpoint", e.getId()).param("since", in.since()).param("types", typesParam)
                .param("by", com.pointregister.config.Auditor.current()).update();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("url", e.getUrl());
        detail.put("since", in.since().toString());
        if (types != null) detail.put("eventTypes", types);
        detail.put("queued", queued);
        audit.record(ctx.organisationId(), ctx.userId(), "WEBHOOK_REDELIVER_BULK", "webhook_endpoint", e.getId(), detail);
        return new BulkResend(m, queued);
    }

    // ---- helpers

    private WebhookEndpoint endpoint(UUID id) {
        WebhookEndpoint e = id == null ? null : WebhookEndpoint.query(cs.getEm()).where(WebhookEndpoint._id, id)
                .andWhereIsNull(WebhookEndpoint._deletedAt).execute();
        if (e == null) throw new ApiError(HttpStatus.NOT_FOUND, "Webhook endpoint not found", "ENDPOINT_NOT_FOUND");
        return e;
    }

    private WebhookDelivery deliveryEntity(UUID id) {
        WebhookDelivery d = id == null ? null : WebhookDelivery.query(cs.getEm()).where(WebhookDelivery._id, id)
                .andWhereIsNull(WebhookDelivery._deletedAt).execute();
        if (d == null) throw new ApiError(HttpStatus.NOT_FOUND, "Webhook delivery not found", "DELIVERY_NOT_FOUND");
        return d;
    }

    /** Endpoints are changed by people of the organisation: never in a support session (a secret is shown). */
    private static RequestContext requirePerson() {
        RequestContext ctx = RequestContext.current();
        if (ctx.isSupport()) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Webhook endpoints are not changed in a support session.", "NOT_IN_SUPPORT_SESSION");
        }
        return ctx;
    }

    static void requireVersion(WebhookEndpoint e, Long version) {
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (version != e.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "Someone changed this endpoint meanwhile. Read it again.", "VERSION_CONFLICT");
        }
    }

    /** 400 {@code MAX_CONCURRENCY_INVALID} outside 1 to 10. */
    static int maxConcurrency(int n) {
        if (n < 1 || n > 10) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Send 1 to 10 deliveries at once.", "MAX_CONCURRENCY_INVALID");
        }
        return n;
    }

    static String description(String in) {
        if (in == null || in.isBlank()) return null;
        String d = in.strip();
        if (d.length() > 500) throw new ApiError(HttpStatus.BAD_REQUEST, "Keep the description to 500 characters.", "DESCRIPTION_TOO_LONG");
        return d;
    }

    /** The branches filtered on, each of the organisation. 404 {@code BRANCH_NOT_FOUND}. */
    private UUID[] branches(List<UUID> in) {
        if (in == null || in.isEmpty()) return new UUID[0];
        List<UUID> ids = new ArrayList<>(new LinkedHashSet<>(in.stream().filter(java.util.Objects::nonNull).toList()));
        if (ids.isEmpty()) return new UUID[0];
        Long found = cs.sql("SELECT count(*) FROM branch WHERE deleted_at IS NULL AND id IN (:ids)").param("ids", ids).scalar(Long.class);
        if (found == null || found != ids.size()) throw new ApiError(HttpStatus.NOT_FOUND, "Branch not found", "BRANCH_NOT_FOUND");
        return ids.toArray(UUID[]::new);
    }

    /** The sectors filtered on, each one the organisation has. 404 {@code SECTOR_NOT_FOUND}. */
    private String[] sectors(List<String> in) {
        if (in == null || in.isEmpty()) return new String[0];
        Set<String> codes = new LinkedHashSet<>();
        for (String s : in) if (s != null && !s.isBlank()) codes.add(s.strip().toUpperCase(Locale.ROOT));
        if (codes.isEmpty()) return new String[0];
        Long found = cs.sql("SELECT count(DISTINCT sector_code) FROM organisation_sector WHERE deleted_at IS NULL AND sector_code IN (:codes)")
                .param("codes", List.copyOf(codes)).scalar(Long.class);
        if (found == null || found != codes.size()) throw new ApiError(HttpStatus.NOT_FOUND, "Sector not found", "SECTOR_NOT_FOUND");
        return codes.toArray(String[]::new);
    }

    private EndpointView view(WebhookEndpoint e) {
        long pending = 0, failed = 0;
        if (e.getId() != null) {
            var counts = cs.sql("""
                            SELECT count(*) FILTER (WHERE status = 'PENDING') AS pending,
                                   count(*) FILTER (WHERE status = 'FAILED' AND created_at > now() - interval '7 days') AS failed
                            FROM webhook_delivery WHERE endpoint_id = :id""").param("id", e.getId()).rows().getFirst();
            pending = counts.longValue("pending");
            failed = counts.longValue("failed");
        }
        OffsetDateTime previous = e.getPreviousExpiresAt() != null && e.getPreviousExpiresAt().isAfter(AppTime.now()) ? e.getPreviousExpiresAt() : null;
        return new EndpointView(e.getId(), e.getUrl(), e.getDescription(), list(e.getEvents()),
                e.getBranchIds() == null ? List.of() : Arrays.asList(e.getBranchIds()), list(e.getSectorCodes()), e.getStatus(),
                e.getDisabledReason(), e.getDisabledAt(), e.getLastSuccessAt(), e.getLastFailureAt(), e.getFailingSince(), previous,
                pending, failed, e.getMaxConcurrency(), e.isIncludeImportedAssets(), e.getClientErrorsSince(), e.getVersion(),
                e.getCreatedAt());
    }

    private static List<String> list(String[] a) {
        return a == null ? List.of() : List.of(a);
    }

    static DeliveryView view(WebhookDelivery d) {
        return new DeliveryView(d.getId(), d.getEndpointId(), d.getEventId(), d.getEventType(), d.getStatus(), d.getAttempts(),
                d.getDeferrals(), d.getNextAttemptAt(), d.getLastStatusCode(), d.getLastError(), d.getDeliveredAt(), d.getRedeliveryOf(),
                d.getCreatedAt(), d.getVersion());
    }

    /** A sample body of the event, as receivers get it. */
    static Map<String, Object> sample(String type) {
        return WebhookSamples.of(type);
    }
}
