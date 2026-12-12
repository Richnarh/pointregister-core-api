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

/** An organisation's webhook endpoint: where its events go, which ones, and the secret that signs them. */
@Entity
@Table(name = "webhook_endpoint")
public class WebhookEndpoint extends OrganisationRecord {

    public enum Status { ACTIVE, DISABLED }

    @Column(name = "url")
    private String url;

    @Column(name = "description")
    private String description;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "events", columnDefinition = "text[]")
    private String[] events;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "branch_ids", columnDefinition = "uuid[]")
    private UUID[] branchIds;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "sector_codes", columnDefinition = "text[]")
    private String[] sectorCodes;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status")
    private Status status;

    @Column(name = "disabled_reason")
    private String disabledReason;

    @Column(name = "disabled_at")
    private OffsetDateTime disabledAt;

    @com.pointregister.audit.AuditIgnore
    @Column(name = "secret_encrypted")
    private byte[] secretEncrypted;

    @com.pointregister.audit.AuditIgnore
    @Column(name = "previous_secret")
    private byte[] previousSecret;

    @Column(name = "previous_expires_at")
    private OffsetDateTime previousExpiresAt;

    @com.pointregister.audit.AuditIgnore
    @Column(name = "failing_since")
    private OffsetDateTime failingSince;

    @com.pointregister.audit.AuditIgnore
    @Column(name = "last_success_at")
    private OffsetDateTime lastSuccessAt;

    @com.pointregister.audit.AuditIgnore
    @Column(name = "last_failure_at")
    private OffsetDateTime lastFailureAt;

    /** Since when every answer has been a client error (400, 401, 403, 404, 405, 413, 422); 24 hours of it turns the endpoint off. */
    @com.pointregister.audit.AuditIgnore
    @Column(name = "client_errors_since")
    private OffsetDateTime clientErrorsSince;

    /** How many deliveries are sent to the endpoint at once: 1 to 10. */
    @Column(name = "max_concurrency")
    private int maxConcurrency = 4;

    /** Whether asset.created is sent for the assets an import registers (import.completed is sent either way). */
    @Column(name = "include_imported_assets")
    private boolean includeImportedAssets;

    public static QueryBuilder<WebhookEndpoint> query(EntityManager em) {
        return new QueryBuilder<>(em, WebhookEndpoint.class);
    }

    public OffsetDateTime getClientErrorsSince() {
        return clientErrorsSince;
    }

    public void setClientErrorsSince(OffsetDateTime clientErrorsSince) {
        this.clientErrorsSince = clientErrorsSince;
    }

    public int getMaxConcurrency() {
        return maxConcurrency;
    }

    public void setMaxConcurrency(int maxConcurrency) {
        this.maxConcurrency = maxConcurrency;
    }

    public boolean isIncludeImportedAssets() {
        return includeImportedAssets;
    }

    public void setIncludeImportedAssets(boolean includeImportedAssets) {
        this.includeImportedAssets = includeImportedAssets;
    }

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String[] getEvents() {
        return events;
    }

    public void setEvents(String[] events) {
        this.events = events;
    }

    public UUID[] getBranchIds() {
        return branchIds;
    }

    public void setBranchIds(UUID[] branchIds) {
        this.branchIds = branchIds;
    }

    public String[] getSectorCodes() {
        return sectorCodes;
    }

    public void setSectorCodes(String[] sectorCodes) {
        this.sectorCodes = sectorCodes;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public String getDisabledReason() {
        return disabledReason;
    }

    public void setDisabledReason(String disabledReason) {
        this.disabledReason = disabledReason;
    }

    public OffsetDateTime getDisabledAt() {
        return disabledAt;
    }

    public void setDisabledAt(OffsetDateTime disabledAt) {
        this.disabledAt = disabledAt;
    }

    public byte[] getSecretEncrypted() {
        return secretEncrypted;
    }

    public void setSecretEncrypted(byte[] secretEncrypted) {
        this.secretEncrypted = secretEncrypted;
    }

    public byte[] getPreviousSecret() {
        return previousSecret;
    }

    public void setPreviousSecret(byte[] previousSecret) {
        this.previousSecret = previousSecret;
    }

    public OffsetDateTime getPreviousExpiresAt() {
        return previousExpiresAt;
    }

    public void setPreviousExpiresAt(OffsetDateTime previousExpiresAt) {
        this.previousExpiresAt = previousExpiresAt;
    }

    public OffsetDateTime getFailingSince() {
        return failingSince;
    }

    public void setFailingSince(OffsetDateTime failingSince) {
        this.failingSince = failingSince;
    }

    public OffsetDateTime getLastSuccessAt() {
        return lastSuccessAt;
    }

    public void setLastSuccessAt(OffsetDateTime lastSuccessAt) {
        this.lastSuccessAt = lastSuccessAt;
    }

    public OffsetDateTime getLastFailureAt() {
        return lastFailureAt;
    }

    public void setLastFailureAt(OffsetDateTime lastFailureAt) {
        this.lastFailureAt = lastFailureAt;
    }
}
