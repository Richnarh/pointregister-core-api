package com.pointregister.retail.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.LocalDate;
import java.util.UUID;

/** The cases an outlet sold through a placed asset in a month (the month's first day). */
@Entity
@Table(name = "rtl_volume")
public class SalesVolume extends OrganisationRecord {
    public static final String _placementId = "placementId";
    @Column(name = "placement_id", nullable = false)
    private UUID placementId;

    public static final String _siteId = "siteId";
    @Column(name = "site_id", nullable = false)
    private UUID siteId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _month = "month";
    @Column(name = "month", nullable = false)
    private LocalDate month;

    public static final String _cases = "cases";
    @Column(name = "cases", nullable = false)
    private int cases;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getPlacementId() {
        return placementId;
    }

    public void setPlacementId(UUID placementId) {
        this.placementId = placementId;
    }

    public UUID getSiteId() {
        return siteId;
    }

    public void setSiteId(UUID siteId) {
        this.siteId = siteId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public LocalDate getMonth() {
        return month;
    }

    public void setMonth(LocalDate month) {
        this.month = month;
    }

    public int getCases() {
        return cases;
    }

    public void setCases(int cases) {
        this.cases = cases;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<SalesVolume> query(EntityManager em) {
        return new QueryBuilder<>(em, SalesVolume.class);
    }
}
