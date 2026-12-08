package com.pointregister.ngo.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** The end-of-project handover of assets to a recipient outside the organisation. */
@Entity
@Table(name = "project_handover")
public class ProjectHandover extends OrganisationRecord {
    public enum RecipientType { COMMUNITY, GOVERNMENT, PARTNER, BENEFICIARY, OTHER }
    public enum Status { DRAFT, COMPLETED, CANCELLED }

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _branchId = "branchId";
    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    public static final String _grantId = "grantId";
    @Column(name = "grant_id")
    private UUID grantId;

    public static final String _recipientType = "recipientType";
    @Enumerated(EnumType.STRING)
    @Column(name = "recipient_type", nullable = false)
    private RecipientType recipientType;

    public static final String _recipientName = "recipientName";
    @Column(name = "recipient_name", nullable = false)
    private String recipientName;

    public static final String _recipientContact = "recipientContact";
    @Column(name = "recipient_contact")
    private String recipientContact;

    public static final String _plannedOn = "plannedOn";
    @Column(name = "planned_on")
    private LocalDate plannedOn;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _handedOn = "handedOn";
    @Column(name = "handed_on")
    private LocalDate handedOn;

    public static final String _signedByName = "signedByName";
    @Column(name = "signed_by_name")
    private String signedByName;

    public static final String _signedByRole = "signedByRole";
    @Column(name = "signed_by_role")
    private String signedByRole;

    public static final String _witnessName = "witnessName";
    @Column(name = "witness_name")
    private String witnessName;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public static final String _cancelReason = "cancelReason";
    @Column(name = "cancel_reason")
    private String cancelReason;

    public static final String _closedByMembershipId = "closedByMembershipId";
    @Column(name = "closed_by_membership_id")
    private UUID closedByMembershipId;

    public static final String _closedAt = "closedAt";
    @Column(name = "closed_at")
    private OffsetDateTime closedAt;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public UUID getBranchId() {
        return branchId;
    }

    public void setBranchId(UUID branchId) {
        this.branchId = branchId;
    }

    public UUID getGrantId() {
        return grantId;
    }

    public void setGrantId(UUID grantId) {
        this.grantId = grantId;
    }

    public RecipientType getRecipientType() {
        return recipientType;
    }

    public void setRecipientType(RecipientType recipientType) {
        this.recipientType = recipientType;
    }

    public String getRecipientName() {
        return recipientName;
    }

    public void setRecipientName(String recipientName) {
        this.recipientName = recipientName;
    }

    public String getRecipientContact() {
        return recipientContact;
    }

    public void setRecipientContact(String recipientContact) {
        this.recipientContact = recipientContact;
    }

    public LocalDate getPlannedOn() {
        return plannedOn;
    }

    public void setPlannedOn(LocalDate plannedOn) {
        this.plannedOn = plannedOn;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public LocalDate getHandedOn() {
        return handedOn;
    }

    public void setHandedOn(LocalDate handedOn) {
        this.handedOn = handedOn;
    }

    public String getSignedByName() {
        return signedByName;
    }

    public void setSignedByName(String signedByName) {
        this.signedByName = signedByName;
    }

    public String getSignedByRole() {
        return signedByRole;
    }

    public void setSignedByRole(String signedByRole) {
        this.signedByRole = signedByRole;
    }

    public String getWitnessName() {
        return witnessName;
    }

    public void setWitnessName(String witnessName) {
        this.witnessName = witnessName;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public String getCancelReason() {
        return cancelReason;
    }

    public void setCancelReason(String cancelReason) {
        this.cancelReason = cancelReason;
    }

    public UUID getClosedByMembershipId() {
        return closedByMembershipId;
    }

    public void setClosedByMembershipId(UUID closedByMembershipId) {
        this.closedByMembershipId = closedByMembershipId;
    }

    public OffsetDateTime getClosedAt() {
        return closedAt;
    }

    public void setClosedAt(OffsetDateTime closedAt) {
        this.closedAt = closedAt;
    }

    public static QueryBuilder<ProjectHandover> query(EntityManager em) {
        return new QueryBuilder<>(em, ProjectHandover.class);
    }
}
