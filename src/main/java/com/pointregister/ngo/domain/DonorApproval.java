package com.pointregister.ngo.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** A request to the donor to let some of a grant's assets leave, and the donor's answer. */
@Entity
@Table(name = "donor_approval")
public class DonorApproval extends OrganisationRecord {
    public enum Purpose { DISPOSAL, TRANSFER, HANDOVER, OTHER }
    public enum Status { REQUESTED, APPROVED, REFUSED, WITHDRAWN }

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _grantId = "grantId";
    @Column(name = "grant_id", nullable = false)
    private UUID grantId;

    public static final String _purpose = "purpose";
    @Enumerated(EnumType.STRING)
    @Column(name = "purpose", nullable = false)
    private Purpose purpose;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _requestedOn = "requestedOn";
    @Column(name = "requested_on", nullable = false)
    private LocalDate requestedOn;

    public static final String _requestNote = "requestNote";
    @Column(name = "request_note")
    private String requestNote;

    public static final String _approverName = "approverName";
    @Column(name = "approver_name")
    private String approverName;

    public static final String _decidedOn = "decidedOn";
    @Column(name = "decided_on")
    private LocalDate decidedOn;

    public static final String _reference = "reference";
    @Column(name = "reference")
    private String reference;

    public static final String _decisionNote = "decisionNote";
    @Column(name = "decision_note")
    private String decisionNote;

    public static final String _recordedByMembershipId = "recordedByMembershipId";
    @Column(name = "recorded_by_membership_id")
    private UUID recordedByMembershipId;

    public static final String _recordedAt = "recordedAt";
    @Column(name = "recorded_at")
    private OffsetDateTime recordedAt;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public UUID getGrantId() {
        return grantId;
    }

    public void setGrantId(UUID grantId) {
        this.grantId = grantId;
    }

    public Purpose getPurpose() {
        return purpose;
    }

    public void setPurpose(Purpose purpose) {
        this.purpose = purpose;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public LocalDate getRequestedOn() {
        return requestedOn;
    }

    public void setRequestedOn(LocalDate requestedOn) {
        this.requestedOn = requestedOn;
    }

    public String getRequestNote() {
        return requestNote;
    }

    public void setRequestNote(String requestNote) {
        this.requestNote = requestNote;
    }

    public String getApproverName() {
        return approverName;
    }

    public void setApproverName(String approverName) {
        this.approverName = approverName;
    }

    public LocalDate getDecidedOn() {
        return decidedOn;
    }

    public void setDecidedOn(LocalDate decidedOn) {
        this.decidedOn = decidedOn;
    }

    public String getReference() {
        return reference;
    }

    public void setReference(String reference) {
        this.reference = reference;
    }

    public String getDecisionNote() {
        return decisionNote;
    }

    public void setDecisionNote(String decisionNote) {
        this.decisionNote = decisionNote;
    }

    public UUID getRecordedByMembershipId() {
        return recordedByMembershipId;
    }

    public void setRecordedByMembershipId(UUID recordedByMembershipId) {
        this.recordedByMembershipId = recordedByMembershipId;
    }

    public OffsetDateTime getRecordedAt() {
        return recordedAt;
    }

    public void setRecordedAt(OffsetDateTime recordedAt) {
        this.recordedAt = recordedAt;
    }

    public static QueryBuilder<DonorApproval> query(EntityManager em) {
        return new QueryBuilder<>(em, DonorApproval.class);
    }
}
