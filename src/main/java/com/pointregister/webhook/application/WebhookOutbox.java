package com.pointregister.webhook.application;

import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.DeviceContext;
import com.pointregister.utils.JavaUtils;
import com.pointregister.utils.RequestContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Writes webhook events, in the caller's transaction: a change that rolls back sends nothing. The worker
 * ({@link WebhookWorker}) fans each one out to the organisation's endpoints that want it. Raw SQL: an append-only
 * outbox, written by every module that raises an event.
 * <p>
 * Every body carries {@code sequence}, from one database sequence: it increases with each event of the organisation
 * (with gaps), so a receiver can tell an older message that arrives late. Each event also records where the change
 * came from ({@code source}): IMPORT (inside {@link #withSource}), API (an API key), MOBILE (a device), APP (a signed-in
 * person), or none (the system).
 */
@Service
@Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
public class WebhookOutbox {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    public static final String IMPORT = "IMPORT";
    private static final ThreadLocal<String> SOURCE = new ThreadLocal<>();

    private final CrudService cs;

    public WebhookOutbox(CrudService cs) {
        this.cs = cs;
    }

    /** Runs {@code work} with its events marked as coming from {@code source} (IMPORT: an import's rows). */
    public static <T> T withSource(String source, Supplier<T> work) {
        String before = SOURCE.get();
        SOURCE.set(source);
        try {
            return work.get();
        } finally {
            if (before == null) SOURCE.remove();
            else SOURCE.set(before);
        }
    }

    /** Where the change being made came from: see the class comment. */
    static String source() {
        String set = SOURCE.get();
        if (set != null) return set;
        RequestContext ctx = RequestContext.find().orElse(null);
        if (ctx != null && ctx.isApiKey()) return "API";
        if (DeviceContext.current().isPresent()) return "MOBILE";
        return ctx != null ? "APP" : null;
    }

    /**
     * Whether the organisation has an active endpoint for the event: a caller builds the event's data only then (most
     * organisations have none).
     */
    public boolean wants(UUID organisationId, String type) {
        return Boolean.TRUE.equals(cs.sql("""
                        SELECT EXISTS (SELECT 1 FROM webhook_endpoint WHERE organisation_id = :org AND deleted_at IS NULL
                                       AND status = 'ACTIVE' AND :type = ANY (events))""")
                .param("org", organisationId).param("type", type).scalar(Boolean.class));
    }

    /**
     * Records an event of the organisation: {@code branchId} and {@code sectorCode} are what endpoints filter on;
     * {@code data} the snapshot sent. Returns the event's id (also the body's {@code id}).
     */
    public UUID publish(UUID organisationId, String type, UUID branchId, String sectorCode, Map<String, ?> data) {
        UUID id = JavaUtils.genId();
        OffsetDateTime now = AppTime.now();
        Long sequence = cs.sql("SELECT nextval('webhook_event_seq')").scalar(Long.class);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("type", type);
        body.put("sequence", sequence);
        body.put("createdAt", now.toString());
        body.put("organisationId", organisationId);
        body.put("data", data == null ? Map.of() : data);
        cs.sql("""
                        INSERT INTO webhook_outbox (id, organisation_id, event_type, branch_id, sector_code, payload, source, sequence, created_at)
                        VALUES (:id, :org, :type, :branch, :sector, CAST(:payload AS jsonb), :source, :sequence, :at)""")
                .param("id", id).param("org", organisationId).param("type", type).param("branch", branchId).param("sector", sectorCode)
                .param("payload", JSON.writeValueAsString(body)).param("source", source()).param("sequence", sequence).param("at", now)
                .update();
        return id;
    }
}
