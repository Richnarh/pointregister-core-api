package com.pointregister.energy.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** An HSE inspection to be done again and again: an asset or a location, the checklist, how often. */
@Entity
@Table(name = "hse_round")
public class HseRound extends OrganisationRecord {

    public static final String _branchId = "branchId";
    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id")
    private UUID assetId;

    public static final String _locationId = "locationId";
    @Column(name = "location_id")
    private UUID locationId;

    public static final String _templateId = "templateId";
    @Column(name = "template_id", nullable = false)
    private UUID templateId;

    public static final String _name = "name";
    @Column(name = "name", nullable = false)
    private String name;

    public static final String _everyDays = "everyDays";
    @Column(name = "every_days", nullable = false)
    private int everyDays;

    public static final String _startsOn = "startsOn";
    @Column(name = "starts_on", nullable = false)
    private LocalDate startsOn;

    public static final String _active = "active";
    @Column(name = "active", nullable = false)
    private boolean active;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getBranchId() {
        return branchId;
    }

    public void setBranchId(UUID branchId) {
        this.branchId = branchId;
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

    public UUID getTemplateId() {
        return templateId;
    }

    public void setTemplateId(UUID templateId) {
        this.templateId = templateId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public int getEveryDays() {
        return everyDays;
    }

    public void setEveryDays(int everyDays) {
        this.everyDays = everyDays;
    }

    public LocalDate getStartsOn() {
        return startsOn;
    }

    public void setStartsOn(LocalDate startsOn) {
        this.startsOn = startsOn;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<HseRound> query(EntityManager em) {
        return new QueryBuilder<>(em, HseRound.class);
    }
}
