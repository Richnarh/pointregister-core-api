package com.pointregister.business.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** A leaver's clearance: every asset they hold returned, passed on or lost, then cleared with a certificate. */
@Entity
@Table(name = "biz_clearance")
public class LeaverClearance extends OrganisationRecord {
    public enum Reason { RESIGNED, CONTRACT_ENDED, RETIRED, DISMISSED, TRANSFERRED, OTHER }

    public enum Status { OPEN, CLEARED, CANCELLED }

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _membershipId = "membershipId";
    @Column(name = "membership_id", nullable = false)
    private UUID membershipId;

    public static final String _memberName = "memberName";
    @Column(name = "member_name", nullable = false)
    private String memberName;

    public static final String _branchId = "branchId";
    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    public static final String _lastDay = "lastDay";
    @Column(name = "last_day", nullable = false)
    private LocalDate lastDay;

    public static final String _reason = "reason";
    @Enumerated(EnumType.STRING)
    @Column(name = "reason", nullable = false)
    private Reason reason;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _clearedAt = "clearedAt";
    @Column(name = "cleared_at")
    private OffsetDateTime clearedAt;

    public static final String _clearedByMembershipId = "clearedByMembershipId";
    @Column(name = "cleared_by_membership_id")
    private UUID clearedByMembershipId;

    public static final String _cancelledAt = "cancelledAt";
    @Column(name = "cancelled_at")
    private OffsetDateTime cancelledAt;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public UUID getMembershipId() {
        return membershipId;
    }

    public void setMembershipId(UUID membershipId) {
        this.membershipId = membershipId;
    }

    public String getMemberName() {
        return memberName;
    }

    public void setMemberName(String memberName) {
        this.memberName = memberName;
    }

    public UUID getBranchId() {
        return branchId;
    }

    public void setBranchId(UUID branchId) {
        this.branchId = branchId;
    }

    public LocalDate getLastDay() {
        return lastDay;
    }

    public void setLastDay(LocalDate lastDay) {
        this.lastDay = lastDay;
    }

    public Reason getReason() {
        return reason;
    }

    public void setReason(Reason reason) {
        this.reason = reason;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public OffsetDateTime getClearedAt() {
        return clearedAt;
    }

    public void setClearedAt(OffsetDateTime clearedAt) {
        this.clearedAt = clearedAt;
    }

    public UUID getClearedByMembershipId() {
        return clearedByMembershipId;
    }

    public void setClearedByMembershipId(UUID clearedByMembershipId) {
        this.clearedByMembershipId = clearedByMembershipId;
    }

    public OffsetDateTime getCancelledAt() {
        return cancelledAt;
    }

    public void setCancelledAt(OffsetDateTime cancelledAt) {
        this.cancelledAt = cancelledAt;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<LeaverClearance> query(EntityManager em) {
        return new QueryBuilder<>(em, LeaverClearance.class);
    }
}
