package com.pointregister.webhook.application;

import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Writes webhook events, in the caller's transaction: a change that rolls back sends nothing. The worker
 * ({@link WebhookWorker}) fans each one out to the organisation's endpoints that want it. Raw SQL: an append-only
 * outbox, written by every module that raises an event.
 */
@Service
@Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
public class WebhookOutbox {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final CrudService cs;

    public WebhookOutbox(CrudService cs) {
        this.cs = cs;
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
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", id);
        body.put("type", type);
        body.put("createdAt", now.toString());
        body.put("organisationId", organisationId);
        body.put("data", data == null ? Map.of() : data);
        cs.sql("""
                        INSERT INTO webhook_outbox (id, organisation_id, event_type, branch_id, sector_code, payload, created_at)
                        VALUES (:id, :org, :type, :branch, :sector, CAST(:payload AS jsonb), :at)""")
                .param("id", id).param("org", organisationId).param("type", type).param("branch", branchId).param("sector", sectorCode)
                .param("payload", JSON.writeValueAsString(body)).param("at", now).update();
        return id;
    }
}
