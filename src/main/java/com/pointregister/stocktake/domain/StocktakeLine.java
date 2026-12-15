package com.pointregister.stocktake.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.OffsetDateTime;
import java.util.UUID;

/** One asset of a stock-take: expected at the start or found unexpectedly, its result and how it was reconciled. */
@Entity
@Table(name = "stocktake_variance")
public class StocktakeLine extends OrganisationRecord {
    public enum Result { PENDING, FOUND, WRONG_LOCATION, UNEXPECTED, MISSING }

    public enum Resolution { MARK_MISSING, RELOCATE, MARK_FOUND, IGNORE }

    public static final String _stocktakeId = "stocktakeId";
    @Column(name = "stocktake_id", nullable = false)
    private UUID stocktakeId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    @Column(name = "expected", nullable = false)
    private boolean expected;

    @Column(name = "expected_location_id")
    private UUID expectedLocationId;

    @Column(name = "expected_status")
    private String expectedStatus;

    @Column(name = "found_location_id")
    private UUID foundLocationId;

    public static final String _result = "result";
    @Enumerated(EnumType.STRING)
    @Column(name = "result", nullable = false)
    private Result result = Result.PENDING;

    @Column(name = "first_scanned_at")
    private OffsetDateTime firstScannedAt;

    public static final String _resolution = "resolution";
    @Enumerated(EnumType.STRING)
    @Column(name = "resolution")
    private Resolution resolution;

    @Column(name = "resolution_note")
    private String resolutionNote;

    @Column(name = "resolved_by_membership_id")
    private UUID resolvedByMembershipId;

    @Column(name = "resolved_at")
    private OffsetDateTime resolvedAt;

    @Column(name = "event_id")
    private UUID eventId;

    public UUID getStocktakeId() {
        return stocktakeId;
    }

    public void setStocktakeId(UUID stocktakeId) {
        this.stocktakeId = stocktakeId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public boolean isExpected() {
        return expected;
    }

    public void setExpected(boolean expected) {
        this.expected = expected;
    }

    public UUID getExpectedLocationId() {
        return expectedLocationId;
    }

    public void setExpectedLocationId(UUID expectedLocationId) {
        this.expectedLocationId = expectedLocationId;
    }

    public String getExpectedStatus() {
        return expectedStatus;
    }

    public void setExpectedStatus(String expectedStatus) {
        this.expectedStatus = expectedStatus;
    }

    public UUID getFoundLocationId() {
        return foundLocationId;
    }

    public void setFoundLocationId(UUID foundLocationId) {
        this.foundLocationId = foundLocationId;
    }

    public Result getResult() {
        return result;
    }

    public void setResult(Result result) {
        this.result = result;
    }

    public OffsetDateTime getFirstScannedAt() {
        return firstScannedAt;
    }

    public void setFirstScannedAt(OffsetDateTime firstScannedAt) {
        this.firstScannedAt = firstScannedAt;
    }

    public Resolution getResolution() {
        return resolution;
    }

    public void setResolution(Resolution resolution) {
        this.resolution = resolution;
    }

    public String getResolutionNote() {
        return resolutionNote;
    }

    public void setResolutionNote(String resolutionNote) {
        this.resolutionNote = resolutionNote;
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

    public UUID getEventId() {
        return eventId;
    }

    public void setEventId(UUID eventId) {
        this.eventId = eventId;
    }

    public static QueryBuilder<StocktakeLine> query(EntityManager em) {
        return new QueryBuilder<>(em, StocktakeLine.class);
    }

    public static final String _conditionSeen = "conditionSeen";
    @Column(name = "condition_seen")
    private String conditionSeen;

    public String getConditionSeen() {
        return conditionSeen;
    }

    public void setConditionSeen(String conditionSeen) {
        this.conditionSeen = conditionSeen;
    }
}
