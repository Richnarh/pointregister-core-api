package com.pointregister.stocktake.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.OffsetDateTime;
import java.util.UUID;

/** A count of one branch (all of it, or some of its locations): drafted, counted, reconciled, closed. */
@Entity
@Table(name = "stocktake")
public class Stocktake extends OrganisationRecord {
    public enum Status { DRAFT, COUNTING, RECONCILING, CLOSED, CANCELLED }

    public static final String _number = "number";
    @Column(name = "number", nullable = false, updatable = false)
    private String number;

    @Column(name = "name", nullable = false)
    private String name;

    public static final String _branchId = "branchId";
    @Column(name = "branch_id", nullable = false, updatable = false)
    private UUID branchId;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.DRAFT;

    @Column(name = "note")
    private String note;

    @Column(name = "started_at")
    private OffsetDateTime startedAt;

    @Column(name = "started_by_membership_id")
    private UUID startedByMembershipId;

    @Column(name = "counted_at")
    private OffsetDateTime countedAt;

    @Column(name = "closed_at")
    private OffsetDateTime closedAt;

    @Column(name = "closed_by_membership_id")
    private UUID closedByMembershipId;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public UUID getBranchId() {
        return branchId;
    }

    public void setBranchId(UUID branchId) {
        this.branchId = branchId;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public OffsetDateTime getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(OffsetDateTime startedAt) {
        this.startedAt = startedAt;
    }

    public UUID getStartedByMembershipId() {
        return startedByMembershipId;
    }

    public void setStartedByMembershipId(UUID startedByMembershipId) {
        this.startedByMembershipId = startedByMembershipId;
    }

    public OffsetDateTime getCountedAt() {
        return countedAt;
    }

    public void setCountedAt(OffsetDateTime countedAt) {
        this.countedAt = countedAt;
    }

    public OffsetDateTime getClosedAt() {
        return closedAt;
    }

    public void setClosedAt(OffsetDateTime closedAt) {
        this.closedAt = closedAt;
    }

    public UUID getClosedByMembershipId() {
        return closedByMembershipId;
    }

    public void setClosedByMembershipId(UUID closedByMembershipId) {
        this.closedByMembershipId = closedByMembershipId;
    }

    public static QueryBuilder<Stocktake> query(EntityManager em) {
        return new QueryBuilder<>(em, Stocktake.class);
    }

    public static final String _selfClosed = "selfClosed";
    @Column(name = "self_closed")
    private boolean selfClosed;

    public boolean isSelfClosed() {
        return selfClosed;
    }

    public void setSelfClosed(boolean selfClosed) {
        this.selfClosed = selfClosed;
    }
}
