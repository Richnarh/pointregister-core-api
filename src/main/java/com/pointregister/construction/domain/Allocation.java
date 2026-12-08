package com.pointregister.construction.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** An asset allocated to a project from a day until released, at a rate a day charged to the project. */
@Entity
@Table(name = "con_allocation")
public class Allocation extends OrganisationRecord {
    public static final String _projectId = "projectId";
    @Column(name = "project_id", nullable = false)
    private UUID projectId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _allocatedOn = "allocatedOn";
    @Column(name = "allocated_on", nullable = false)
    private LocalDate allocatedOn;

    public static final String _releasedOn = "releasedOn";
    @Column(name = "released_on")
    private LocalDate releasedOn;

    public static final String _ratePerDay = "ratePerDay";
    @Column(name = "rate_per_day")
    private BigDecimal ratePerDay;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public static final String _releaseNote = "releaseNote";
    @Column(name = "release_note")
    private String releaseNote;

    public UUID getProjectId() {
        return projectId;
    }

    public void setProjectId(UUID projectId) {
        this.projectId = projectId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public LocalDate getAllocatedOn() {
        return allocatedOn;
    }

    public void setAllocatedOn(LocalDate allocatedOn) {
        this.allocatedOn = allocatedOn;
    }

    public LocalDate getReleasedOn() {
        return releasedOn;
    }

    public void setReleasedOn(LocalDate releasedOn) {
        this.releasedOn = releasedOn;
    }

    public BigDecimal getRatePerDay() {
        return ratePerDay;
    }

    public void setRatePerDay(BigDecimal ratePerDay) {
        this.ratePerDay = ratePerDay;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public String getReleaseNote() {
        return releaseNote;
    }

    public void setReleaseNote(String releaseNote) {
        this.releaseNote = releaseNote;
    }

    public static QueryBuilder<Allocation> query(EntityManager em) {
        return new QueryBuilder<>(em, Allocation.class);
    }
}
