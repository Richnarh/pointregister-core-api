package com.pointregister.business.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.OffsetDateTime;
import java.util.UUID;

/** An asset issued against an equipment request, with its custody record. */
@Entity
@Table(name = "biz_request_issue")
public class RequestIssue extends OrganisationRecord {

    public static final String _requestId = "requestId";
    @Column(name = "request_id", nullable = false)
    private UUID requestId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _custodyId = "custodyId";
    @Column(name = "custody_id")
    private UUID custodyId;

    public static final String _issuedAt = "issuedAt";
    @Column(name = "issued_at", nullable = false)
    private OffsetDateTime issuedAt;

    public UUID getRequestId() {
        return requestId;
    }

    public void setRequestId(UUID requestId) {
        this.requestId = requestId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public UUID getCustodyId() {
        return custodyId;
    }

    public void setCustodyId(UUID custodyId) {
        this.custodyId = custodyId;
    }

    public OffsetDateTime getIssuedAt() {
        return issuedAt;
    }

    public void setIssuedAt(OffsetDateTime issuedAt) {
        this.issuedAt = issuedAt;
    }

    public static QueryBuilder<RequestIssue> query(EntityManager em) {
        return new QueryBuilder<>(em, RequestIssue.class);
    }
}
