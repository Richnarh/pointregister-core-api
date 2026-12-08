package com.pointregister.apikey.domain;

import com.pointregister.audit.AuditIgnore;
import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.EntityManager;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * An organisation's API key. It acts as its service membership ({@link #getMembershipId}); its scopes narrow what
 * that membership's role allows. Only the SHA-256 of the key is kept.
 */
@Entity
@Table(name = "api_key")
public class ApiKey extends OrganisationRecord {
    public enum Status { ACTIVE, REVOKED }

    public static final String _membershipId = "membershipId";
    @Column(name = "membership_id", nullable = false, updatable = false)
    private UUID membershipId;

    public static final String _name = "name";
    @Column(name = "name", nullable = false)
    private String name;

    @Column(name = "description")
    private String description;

    public static final String _prefix = "prefix";
    @Column(name = "prefix", nullable = false, updatable = false)
    private String prefix;

    @AuditIgnore
    @Column(name = "key_hash", nullable = false)
    private String keyHash;

    @AuditIgnore
    @Column(name = "previous_hash")
    private String previousHash;

    @Column(name = "previous_expires_at")
    private OffsetDateTime previousExpiresAt;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.ACTIVE;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "scopes", nullable = false, columnDefinition = "text[]")
    private List<String> scopes = new ArrayList<>();

    @Column(name = "rate_limit", nullable = false)
    private int rateLimit = 120;

    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "allowed_ips", nullable = false, columnDefinition = "text[]")
    private List<String> allowedIps = new ArrayList<>();

    public static final String _expiresAt = "expiresAt";
    @Column(name = "expires_at")
    private OffsetDateTime expiresAt;

    /** Written by the usage counter (native SQL, at most once a minute); never by an entity save. */
    @Column(name = "last_used_at", insertable = false, updatable = false)
    private OffsetDateTime lastUsedAt;

    @Column(name = "revoked_at")
    private OffsetDateTime revokedAt;

    @Column(name = "revoked_by")
    private String revokedBy;

    public static QueryBuilder<ApiKey> query(EntityManager em) {
        return new QueryBuilder<>(em, ApiKey.class);
    }

    public UUID getMembershipId() {
        return membershipId;
    }

    public void setMembershipId(UUID membershipId) {
        this.membershipId = membershipId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getPrefix() {
        return prefix;
    }

    public void setPrefix(String prefix) {
        this.prefix = prefix;
    }

    public String getKeyHash() {
        return keyHash;
    }

    public void setKeyHash(String keyHash) {
        this.keyHash = keyHash;
    }

    public String getPreviousHash() {
        return previousHash;
    }

    public void setPreviousHash(String previousHash) {
        this.previousHash = previousHash;
    }

    public OffsetDateTime getPreviousExpiresAt() {
        return previousExpiresAt;
    }

    public void setPreviousExpiresAt(OffsetDateTime previousExpiresAt) {
        this.previousExpiresAt = previousExpiresAt;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public List<String> getScopes() {
        return scopes;
    }

    public void setScopes(List<String> scopes) {
        this.scopes = new ArrayList<>(scopes);
    }

    public int getRateLimit() {
        return rateLimit;
    }

    public void setRateLimit(int rateLimit) {
        this.rateLimit = rateLimit;
    }

    public List<String> getAllowedIps() {
        return allowedIps;
    }

    public void setAllowedIps(List<String> allowedIps) {
        this.allowedIps = new ArrayList<>(allowedIps);
    }

    public OffsetDateTime getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(OffsetDateTime expiresAt) {
        this.expiresAt = expiresAt;
    }

    public OffsetDateTime getLastUsedAt() {
        return lastUsedAt;
    }

    public OffsetDateTime getRevokedAt() {
        return revokedAt;
    }

    public void setRevokedAt(OffsetDateTime revokedAt) {
        this.revokedAt = revokedAt;
    }

    public String getRevokedBy() {
        return revokedBy;
    }

    public void setRevokedBy(String revokedBy) {
        this.revokedBy = revokedBy;
    }
}
