package com.pointregister.land.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** An encroachment found on a parcel, the actions taken and whether it is resolved. */
@Entity
@Table(name = "land_encroachment")
public class LandEncroachment extends OrganisationRecord {
    public enum Kind { STRUCTURE, FARMING, SAND_WINNING, FENCE, DUMPING, OTHER }

    public enum Status { OPEN, RESOLVED }

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _patrolId = "patrolId";
    @Column(name = "patrol_id")
    private UUID patrolId;

    public static final String _foundOn = "foundOn";
    @Column(name = "found_on", nullable = false)
    private LocalDate foundOn;

    public static final String _kind = "kind";
    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false)
    private Kind kind;

    public static final String _description = "description";
    @Column(name = "description", nullable = false)
    private String description;

    public static final String _encroacher = "encroacher";
    @Column(name = "encroacher")
    private String encroacher;

    public static final String _actions = "actions";
    @org.hibernate.annotations.ColumnTransformer(write = "?::jsonb")
    @Column(name = "actions", nullable = false, columnDefinition = "jsonb")
    private String actions = "[]";

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.OPEN;

    public static final String _resolvedOn = "resolvedOn";
    @Column(name = "resolved_on")
    private LocalDate resolvedOn;

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public UUID getPatrolId() {
        return patrolId;
    }

    public void setPatrolId(UUID patrolId) {
        this.patrolId = patrolId;
    }

    public LocalDate getFoundOn() {
        return foundOn;
    }

    public void setFoundOn(LocalDate foundOn) {
        this.foundOn = foundOn;
    }

    public Kind getKind() {
        return kind;
    }

    public void setKind(Kind kind) {
        this.kind = kind;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getEncroacher() {
        return encroacher;
    }

    public void setEncroacher(String encroacher) {
        this.encroacher = encroacher;
    }

    public String getActions() {
        return actions;
    }

    public void setActions(String actions) {
        this.actions = actions;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public LocalDate getResolvedOn() {
        return resolvedOn;
    }

    public void setResolvedOn(LocalDate resolvedOn) {
        this.resolvedOn = resolvedOn;
    }

    public static QueryBuilder<LandEncroachment> query(EntityManager em) {
        return new QueryBuilder<>(em, LandEncroachment.class);
    }
}
