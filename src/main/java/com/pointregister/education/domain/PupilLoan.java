package com.pointregister.education.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.LocalDate;
import java.util.UUID;

/** An asset lent to a pupil: a laptop or tablet, or copies of a textbook set. */
@Entity
@Table(name = "edu_loan")
public class PupilLoan extends OrganisationRecord {
    public enum Status { OUT, RETURNED, LOST }

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _pupilId = "pupilId";
    @Column(name = "pupil_id", nullable = false)
    private UUID pupilId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _termId = "termId";
    @Column(name = "term_id")
    private UUID termId;

    public static final String _quantity = "quantity";
    @Column(name = "quantity", nullable = false)
    private int quantity;

    public static final String _lentOn = "lentOn";
    @Column(name = "lent_on", nullable = false)
    private LocalDate lentOn;

    public static final String _dueOn = "dueOn";
    @Column(name = "due_on", nullable = false)
    private LocalDate dueOn;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _returnedOn = "returnedOn";
    @Column(name = "returned_on")
    private LocalDate returnedOn;

    public static final String _returnedQuantity = "returnedQuantity";
    @Column(name = "returned_quantity")
    private Integer returnedQuantity;

    public static final String _conditionBack = "conditionBack";
    @Column(name = "condition_back")
    private String conditionBack;

    public static final String _lentByMembershipId = "lentByMembershipId";
    @Column(name = "lent_by_membership_id")
    private UUID lentByMembershipId;

    public static final String _receivedByMembershipId = "receivedByMembershipId";
    @Column(name = "received_by_membership_id")
    private UUID receivedByMembershipId;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public static final String _returnNote = "returnNote";
    @Column(name = "return_note")
    private String returnNote;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public UUID getPupilId() {
        return pupilId;
    }

    public void setPupilId(UUID pupilId) {
        this.pupilId = pupilId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public UUID getTermId() {
        return termId;
    }

    public void setTermId(UUID termId) {
        this.termId = termId;
    }

    public int getQuantity() {
        return quantity;
    }

    public void setQuantity(int quantity) {
        this.quantity = quantity;
    }

    public LocalDate getLentOn() {
        return lentOn;
    }

    public void setLentOn(LocalDate lentOn) {
        this.lentOn = lentOn;
    }

    public LocalDate getDueOn() {
        return dueOn;
    }

    public void setDueOn(LocalDate dueOn) {
        this.dueOn = dueOn;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public LocalDate getReturnedOn() {
        return returnedOn;
    }

    public void setReturnedOn(LocalDate returnedOn) {
        this.returnedOn = returnedOn;
    }

    public Integer getReturnedQuantity() {
        return returnedQuantity;
    }

    public void setReturnedQuantity(Integer returnedQuantity) {
        this.returnedQuantity = returnedQuantity;
    }

    public String getConditionBack() {
        return conditionBack;
    }

    public void setConditionBack(String conditionBack) {
        this.conditionBack = conditionBack;
    }

    public UUID getLentByMembershipId() {
        return lentByMembershipId;
    }

    public void setLentByMembershipId(UUID lentByMembershipId) {
        this.lentByMembershipId = lentByMembershipId;
    }

    public UUID getReceivedByMembershipId() {
        return receivedByMembershipId;
    }

    public void setReceivedByMembershipId(UUID receivedByMembershipId) {
        this.receivedByMembershipId = receivedByMembershipId;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public String getReturnNote() {
        return returnNote;
    }

    public void setReturnNote(String returnNote) {
        this.returnNote = returnNote;
    }

    public static QueryBuilder<PupilLoan> query(EntityManager em) {
        return new QueryBuilder<>(em, PupilLoan.class);
    }
}
