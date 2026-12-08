package com.pointregister.ngo.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** A donor's grant or award: its project, currency, asset budget and period, and the rules for what it buys. */
@Entity
@Table(name = "donor_grant")
public class DonorGrant extends OrganisationRecord {
    public enum TitleHolder { ORGANISATION, DONOR, BENEFICIARY, GOVERNMENT }
    public enum Status { ACTIVE, CLOSED }

    public static final String _donorId = "donorId";
    @Column(name = "donor_id", nullable = false)
    private UUID donorId;

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _projectName = "projectName";
    @Column(name = "project_name", nullable = false)
    private String projectName;

    public static final String _currency = "currency";
    @Column(name = "currency", nullable = false)
    private String currency;

    public static final String _budget = "budget";
    @Column(name = "budget")
    private BigDecimal budget;

    public static final String _startsOn = "startsOn";
    @Column(name = "starts_on", nullable = false)
    private LocalDate startsOn;

    public static final String _endsOn = "endsOn";
    @Column(name = "ends_on")
    private LocalDate endsOn;

    public static final String _titleHolder = "titleHolder";
    @Enumerated(EnumType.STRING)
    @Column(name = "title_holder", nullable = false)
    private TitleHolder titleHolder;

    public static final String _needsApproval = "needsApproval";
    @Column(name = "needs_approval", nullable = false)
    private boolean needsApproval;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _closedAt = "closedAt";
    @Column(name = "closed_at")
    private OffsetDateTime closedAt;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getDonorId() {
        return donorId;
    }

    public void setDonorId(UUID donorId) {
        this.donorId = donorId;
    }

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public String getProjectName() {
        return projectName;
    }

    public void setProjectName(String projectName) {
        this.projectName = projectName;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public BigDecimal getBudget() {
        return budget;
    }

    public void setBudget(BigDecimal budget) {
        this.budget = budget;
    }

    public LocalDate getStartsOn() {
        return startsOn;
    }

    public void setStartsOn(LocalDate startsOn) {
        this.startsOn = startsOn;
    }

    public LocalDate getEndsOn() {
        return endsOn;
    }

    public void setEndsOn(LocalDate endsOn) {
        this.endsOn = endsOn;
    }

    public TitleHolder getTitleHolder() {
        return titleHolder;
    }

    public void setTitleHolder(TitleHolder titleHolder) {
        this.titleHolder = titleHolder;
    }

    public boolean isNeedsApproval() {
        return needsApproval;
    }

    public void setNeedsApproval(boolean needsApproval) {
        this.needsApproval = needsApproval;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public OffsetDateTime getClosedAt() {
        return closedAt;
    }

    public void setClosedAt(OffsetDateTime closedAt) {
        this.closedAt = closedAt;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<DonorGrant> query(EntityManager em) {
        return new QueryBuilder<>(em, DonorGrant.class);
    }
}
