package com.pointregister.webhook.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.UUID;

/** One event to one endpoint: its body, where it stands, and when it is tried next. */
@Entity
@Table(name = "webhook_delivery")
public class WebhookDelivery extends OrganisationRecord {

    public enum Status { PENDING, SUCCEEDED, FAILED }

    public static final String _endpointId = "endpointId";
    @Column(name = "endpoint_id")
    private UUID endpointId;

    public static final String _eventId = "eventId";
    @Column(name = "event_id")
    private UUID eventId;

    public static final String _eventType = "eventType";
    @Column(name = "event_type")
    private String eventType;

    @Column(name = "payload", columnDefinition = "jsonb")
    @org.hibernate.annotations.ColumnTransformer(write = "?::jsonb")
    private String payload;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status")
    private Status status;

    @Column(name = "attempts")
    private int attempts;

    @Column(name = "next_attempt_at")
    private OffsetDateTime nextAttemptAt;

    @Column(name = "last_status_code")
    private Integer lastStatusCode;

    @Column(name = "last_error")
    private String lastError;

    @Column(name = "delivered_at")
    private OffsetDateTime deliveredAt;

    /** Times the receiver asked to wait (429 or 503 with Retry-After) and was waited for: 5 at most. */
    @Column(name = "deferrals")
    private int deferrals;

    /** The failed delivery a bulk resend sent again (same event id), or null. */
    @Column(name = "redelivery_of")
    private UUID redeliveryOf;

    public static QueryBuilder<WebhookDelivery> query(EntityManager em) {
        return new QueryBuilder<>(em, WebhookDelivery.class);
    }

    public int getDeferrals() {
        return deferrals;
    }

    public void setDeferrals(int deferrals) {
        this.deferrals = deferrals;
    }

    public UUID getRedeliveryOf() {
        return redeliveryOf;
    }

    public void setRedeliveryOf(UUID redeliveryOf) {
        this.redeliveryOf = redeliveryOf;
    }

    public UUID getEndpointId() {
        return endpointId;
    }

    public void setEndpointId(UUID endpointId) {
        this.endpointId = endpointId;
    }

    public UUID getEventId() {
        return eventId;
    }

    public void setEventId(UUID eventId) {
        this.eventId = eventId;
    }

    public String getEventType() {
        return eventType;
    }

    public void setEventType(String eventType) {
        this.eventType = eventType;
    }

    public String getPayload() {
        return payload;
    }

    public void setPayload(String payload) {
        this.payload = payload;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public int getAttempts() {
        return attempts;
    }

    public void setAttempts(int attempts) {
        this.attempts = attempts;
    }

    public OffsetDateTime getNextAttemptAt() {
        return nextAttemptAt;
    }

    public void setNextAttemptAt(OffsetDateTime nextAttemptAt) {
        this.nextAttemptAt = nextAttemptAt;
    }

    public Integer getLastStatusCode() {
        return lastStatusCode;
    }

    public void setLastStatusCode(Integer lastStatusCode) {
        this.lastStatusCode = lastStatusCode;
    }

    public String getLastError() {
        return lastError;
    }

    public void setLastError(String lastError) {
        this.lastError = lastError;
    }

    public OffsetDateTime getDeliveredAt() {
        return deliveredAt;
    }

    public void setDeliveredAt(OffsetDateTime deliveredAt) {
        this.deliveredAt = deliveredAt;
    }
}
