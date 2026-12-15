package com.pointregister.stocktake.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.OffsetDateTime;
import java.util.UUID;

/** One scan or tick as it came in, and what it did. */
@Entity
@Table(name = "stocktake_scan")
public class StocktakeScan extends OrganisationRecord {
    public enum Method { SCAN, TICK }

    public enum Outcome { FOUND, WRONG_LOCATION, UNEXPECTED, REPEAT, UNKNOWN_CODE }

    public static final String _stocktakeId = "stocktakeId";
    @Column(name = "stocktake_id", nullable = false)
    private UUID stocktakeId;

    public static final String _clientId = "clientId";
    @Column(name = "client_id", nullable = false)
    private String clientId;

    @Enumerated(EnumType.STRING)
    @Column(name = "method", nullable = false)
    private Method method;

    @Column(name = "code")
    private String code;

    @Column(name = "asset_id")
    private UUID assetId;

    @Column(name = "location_id")
    private UUID locationId;

    public static final String _outcome = "outcome";
    @Enumerated(EnumType.STRING)
    @Column(name = "outcome", nullable = false)
    private Outcome outcome;

    public static final String _scannedAt = "scannedAt";
    @Column(name = "scanned_at", nullable = false)
    private OffsetDateTime scannedAt;

    @Column(name = "scanned_by_membership_id")
    private UUID scannedByMembershipId;

    public UUID getStocktakeId() {
        return stocktakeId;
    }

    public void setStocktakeId(UUID stocktakeId) {
        this.stocktakeId = stocktakeId;
    }

    public String getClientId() {
        return clientId;
    }

    public void setClientId(String clientId) {
        this.clientId = clientId;
    }

    public Method getMethod() {
        return method;
    }

    public void setMethod(Method method) {
        this.method = method;
    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public UUID getLocationId() {
        return locationId;
    }

    public void setLocationId(UUID locationId) {
        this.locationId = locationId;
    }

    public Outcome getOutcome() {
        return outcome;
    }

    public void setOutcome(Outcome outcome) {
        this.outcome = outcome;
    }

    public OffsetDateTime getScannedAt() {
        return scannedAt;
    }

    public void setScannedAt(OffsetDateTime scannedAt) {
        this.scannedAt = scannedAt;
    }

    public UUID getScannedByMembershipId() {
        return scannedByMembershipId;
    }

    public void setScannedByMembershipId(UUID scannedByMembershipId) {
        this.scannedByMembershipId = scannedByMembershipId;
    }

    public static QueryBuilder<StocktakeScan> query(EntityManager em) {
        return new QueryBuilder<>(em, StocktakeScan.class);
    }

    public static final String _condition = "condition";
    @Column(name = "condition")
    private String condition;

    public String getCondition() {
        return condition;
    }

    public void setCondition(String condition) {
        this.condition = condition;
    }
}
