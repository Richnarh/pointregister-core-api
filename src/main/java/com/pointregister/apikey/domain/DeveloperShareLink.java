package com.pointregister.apikey.domain;

import com.pointregister.audit.AuditIgnore;
import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;

/**
 * A link that shows the developer docs, read only, to someone outside the organisation (a contractor building the
 * integration) until it expires or is revoked. Only the SHA-256 of its token is kept.
 */
@Entity
@Table(name = "developer_share_link")
public class DeveloperShareLink extends OrganisationRecord {
    public static final String _label = "label";
    @Column(nullable = false)
    private String label;

    @AuditIgnore
    @Column(name = "token_hash", nullable = false, updatable = false)
    private String tokenHash;

    public static final String _expiresAt = "expiresAt";
    @Column(name = "expires_at", nullable = false)
    private OffsetDateTime expiresAt;

    @Column(name = "revoked_at")
    private OffsetDateTime revokedAt;

    @Column(name = "revoked_by")
    private String revokedBy;

    /** Written by the public view's native update: read fresh, never set here. */
    @Column(name = "last_opened_at", insertable = false, updatable = false)
    private OffsetDateTime lastOpenedAt;

    @Column(name = "open_count", insertable = false, updatable = false)
    private int openCount;

    public static QueryBuilder<DeveloperShareLink> query(EntityManager em) {
        return new QueryBuilder<>(em, DeveloperShareLink.class);
    }

    public String getLabel() { return label; }
    public void setLabel(String label) { this.label = label; }
    public String getTokenHash() { return tokenHash; }
    public void setTokenHash(String tokenHash) { this.tokenHash = tokenHash; }
    public OffsetDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(OffsetDateTime expiresAt) { this.expiresAt = expiresAt; }
    public OffsetDateTime getRevokedAt() { return revokedAt; }
    public void setRevokedAt(OffsetDateTime revokedAt) { this.revokedAt = revokedAt; }
    public String getRevokedBy() { return revokedBy; }
    public void setRevokedBy(String revokedBy) { this.revokedBy = revokedBy; }
    public OffsetDateTime getLastOpenedAt() { return lastOpenedAt; }
    public int getOpenCount() { return openCount; }
}
