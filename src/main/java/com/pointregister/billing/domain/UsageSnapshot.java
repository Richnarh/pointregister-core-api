package com.pointregister.billing.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** A sector's asset count and storage on a day, with the limits then. */
@Entity
@Table(name = "usage_snapshot")
public class UsageSnapshot extends OrganisationRecord {
    public static final String _sectorCode = "sectorCode";
    @Column(name = "sector_code", nullable = false)
    private String sectorCode;

    public static final String _takenOn = "takenOn";
    @Column(name = "taken_on", nullable = false)
    private LocalDate takenOn;

    public static final String _assets = "assets";
    @Column(name = "assets", nullable = false)
    private int assets;

    public static final String _storageBytes = "storageBytes";
    @Column(name = "storage_bytes", nullable = false)
    private long storageBytes;

    public static final String _tierCode = "tierCode";
    @Column(name = "tier_code")
    private String tierCode;

    public static final String _assetLimit = "assetLimit";
    @Column(name = "asset_limit")
    private Integer assetLimit;

    public static final String _storageMb = "storageMb";
    @Column(name = "storage_mb")
    private Long storageMb;

    public String getSectorCode() {
        return sectorCode;
    }

    public void setSectorCode(String sectorCode) {
        this.sectorCode = sectorCode;
    }

    public LocalDate getTakenOn() {
        return takenOn;
    }

    public void setTakenOn(LocalDate takenOn) {
        this.takenOn = takenOn;
    }

    public int getAssets() {
        return assets;
    }

    public void setAssets(int assets) {
        this.assets = assets;
    }

    public long getStorageBytes() {
        return storageBytes;
    }

    public void setStorageBytes(long storageBytes) {
        this.storageBytes = storageBytes;
    }

    public String getTierCode() {
        return tierCode;
    }

    public void setTierCode(String tierCode) {
        this.tierCode = tierCode;
    }

    public Integer getAssetLimit() {
        return assetLimit;
    }

    public void setAssetLimit(Integer assetLimit) {
        this.assetLimit = assetLimit;
    }

    public Long getStorageMb() {
        return storageMb;
    }

    public void setStorageMb(Long storageMb) {
        this.storageMb = storageMb;
    }

    public static QueryBuilder<UsageSnapshot> query(EntityManager em) {
        return new QueryBuilder<>(em, UsageSnapshot.class);
    }
}
