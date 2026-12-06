package com.pointregister.religious.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A resolution put to the trustees on property vested in them, and its outcome. */
@Entity
@Table(name = "rel_resolution")
public class Resolution extends OrganisationRecord {
    public enum Action { DISPOSE, TRANSFER, LEASE, MORTGAGE }

    public enum Status { PENDING, APPROVED, REJECTED, WITHDRAWN }

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _action = "action";
    @Enumerated(EnumType.STRING)
    @Column(name = "action", nullable = false)
    private Action action;

    public static final String _assetIds = "assetIds";
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "asset_ids", nullable = false, columnDefinition = "uuid[]")
    private List<UUID> assetIds = new ArrayList<>();

    public static final String _reason = "reason";
    @Column(name = "reason", nullable = false)
    private String reason;

    public static final String _quorum = "quorum";
    @Column(name = "quorum", nullable = false)
    private int quorum;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.PENDING;

    public static final String _decidedAt = "decidedAt";
    @Column(name = "decided_at")
    private OffsetDateTime decidedAt;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public Action getAction() {
        return action;
    }

    public void setAction(Action action) {
        this.action = action;
    }

    public List<UUID> getAssetIds() {
        return assetIds;
    }

    public void setAssetIds(List<UUID> assetIds) {
        this.assetIds = assetIds;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public int getQuorum() {
        return quorum;
    }

    public void setQuorum(int quorum) {
        this.quorum = quorum;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public OffsetDateTime getDecidedAt() {
        return decidedAt;
    }

    public void setDecidedAt(OffsetDateTime decidedAt) {
        this.decidedAt = decidedAt;
    }

    public static QueryBuilder<Resolution> query(EntityManager em) {
        return new QueryBuilder<>(em, Resolution.class);
    }
}
