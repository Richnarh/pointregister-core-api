package com.pointregister.stocktake.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A code scanned at a count that matched no asset (Stores Regulations: an excess is taken on charge). TAKEN_ON_CHARGE:
 * the asset registered for it since; IGNORE: left off the register, with a reason.
 */
@Entity
@Table(name = "stocktake_extra")
public class StocktakeExtra extends OrganisationRecord {
    public enum Resolution { TAKEN_ON_CHARGE, IGNORE }

    public static final String _stocktakeId = "stocktakeId";
    @Column(name = "stocktake_id", nullable = false)
    private UUID stocktakeId;

    public static final String _code = "code";
    @Column(name = "code", nullable = false)
    private String code;

    public static final String _resolution = "resolution";
    @Enumerated(EnumType.STRING)
    @Column(name = "resolution", nullable = false)
    private Resolution resolution;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id")
    private UUID assetId;

    @Column(name = "note")
    private String note;

    @Column(name = "resolved_by_membership_id")
    private UUID resolvedByMembershipId;

    @Column(name = "resolved_at", nullable = false)
    private OffsetDateTime resolvedAt;

    public UUID getStocktakeId() {
        return stocktakeId;
    }

    public void setStocktakeId(UUID stocktakeId) {
        this.stocktakeId = stocktakeId;
    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public Resolution getResolution() {
        return resolution;
    }

    public void setResolution(Resolution resolution) {
        this.resolution = resolution;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public UUID getResolvedByMembershipId() {
        return resolvedByMembershipId;
    }

    public void setResolvedByMembershipId(UUID resolvedByMembershipId) {
        this.resolvedByMembershipId = resolvedByMembershipId;
    }

    public OffsetDateTime getResolvedAt() {
        return resolvedAt;
    }

    public void setResolvedAt(OffsetDateTime resolvedAt) {
        this.resolvedAt = resolvedAt;
    }

    public static QueryBuilder<StocktakeExtra> query(EntityManager em) {
        return new QueryBuilder<>(em, StocktakeExtra.class);
    }
}
