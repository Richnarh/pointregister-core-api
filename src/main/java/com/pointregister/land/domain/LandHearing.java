package com.pointregister.land.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** A court hearing of a parcel's suit. */
@Entity
@Table(name = "land_hearing")
public class LandHearing extends OrganisationRecord {
    public enum Status { SCHEDULED, HEARD, ADJOURNED, JUDGMENT, STRUCK_OUT, SETTLED }

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _suitNumber = "suitNumber";
    @Column(name = "suit_number")
    private String suitNumber;

    public static final String _court = "court";
    @Column(name = "court", nullable = false)
    private String court;

    public static final String _hearingOn = "hearingOn";
    @Column(name = "hearing_on", nullable = false)
    private LocalDate hearingOn;

    public static final String _purpose = "purpose";
    @Column(name = "purpose")
    private String purpose;

    public static final String _lawyer = "lawyer";
    @Column(name = "lawyer")
    private String lawyer;

    public static final String _outcome = "outcome";
    @Column(name = "outcome")
    private String outcome;

    public static final String _adjournedTo = "adjournedTo";
    @Column(name = "adjourned_to")
    private LocalDate adjournedTo;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.SCHEDULED;

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public String getSuitNumber() {
        return suitNumber;
    }

    public void setSuitNumber(String suitNumber) {
        this.suitNumber = suitNumber;
    }

    public String getCourt() {
        return court;
    }

    public void setCourt(String court) {
        this.court = court;
    }

    public LocalDate getHearingOn() {
        return hearingOn;
    }

    public void setHearingOn(LocalDate hearingOn) {
        this.hearingOn = hearingOn;
    }

    public String getPurpose() {
        return purpose;
    }

    public void setPurpose(String purpose) {
        this.purpose = purpose;
    }

    public String getLawyer() {
        return lawyer;
    }

    public void setLawyer(String lawyer) {
        this.lawyer = lawyer;
    }

    public String getOutcome() {
        return outcome;
    }

    public void setOutcome(String outcome) {
        this.outcome = outcome;
    }

    public LocalDate getAdjournedTo() {
        return adjournedTo;
    }

    public void setAdjournedTo(LocalDate adjournedTo) {
        this.adjournedTo = adjournedTo;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public static QueryBuilder<LandHearing> query(EntityManager em) {
        return new QueryBuilder<>(em, LandHearing.class);
    }
}
