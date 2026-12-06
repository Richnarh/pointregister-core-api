package com.pointregister.land.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** A visit to a parcel: pillars, signboard, what was seen. */
@Entity
@Table(name = "land_patrol")
public class LandPatrol extends OrganisationRecord {
    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _visitedOn = "visitedOn";
    @Column(name = "visited_on", nullable = false)
    private LocalDate visitedOn;

    public static final String _visitedBy = "visitedBy";
    @Column(name = "visited_by")
    private String visitedBy;

    public static final String _pillarsIntact = "pillarsIntact";
    @Column(name = "pillars_intact")
    private Boolean pillarsIntact;

    public static final String _signboardStanding = "signboardStanding";
    @Column(name = "signboard_standing")
    private Boolean signboardStanding;

    public static final String _encroachmentFound = "encroachmentFound";
    @Column(name = "encroachment_found", nullable = false)
    private boolean encroachmentFound;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public static final String _latitude = "latitude";
    @Column(name = "latitude")
    private BigDecimal latitude;

    public static final String _longitude = "longitude";
    @Column(name = "longitude")
    private BigDecimal longitude;

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public LocalDate getVisitedOn() {
        return visitedOn;
    }

    public void setVisitedOn(LocalDate visitedOn) {
        this.visitedOn = visitedOn;
    }

    public String getVisitedBy() {
        return visitedBy;
    }

    public void setVisitedBy(String visitedBy) {
        this.visitedBy = visitedBy;
    }

    public Boolean getPillarsIntact() {
        return pillarsIntact;
    }

    public void setPillarsIntact(Boolean pillarsIntact) {
        this.pillarsIntact = pillarsIntact;
    }

    public Boolean getSignboardStanding() {
        return signboardStanding;
    }

    public void setSignboardStanding(Boolean signboardStanding) {
        this.signboardStanding = signboardStanding;
    }

    public boolean isEncroachmentFound() {
        return encroachmentFound;
    }

    public void setEncroachmentFound(boolean encroachmentFound) {
        this.encroachmentFound = encroachmentFound;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public BigDecimal getLatitude() {
        return latitude;
    }

    public void setLatitude(BigDecimal latitude) {
        this.latitude = latitude;
    }

    public BigDecimal getLongitude() {
        return longitude;
    }

    public void setLongitude(BigDecimal longitude) {
        this.longitude = longitude;
    }

    public static QueryBuilder<LandPatrol> query(EntityManager em) {
        return new QueryBuilder<>(em, LandPatrol.class);
    }
}
