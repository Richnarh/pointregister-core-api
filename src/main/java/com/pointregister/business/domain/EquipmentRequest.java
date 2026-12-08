package com.pointregister.business.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** A member asks for equipment: approved or declined, ordered when none is in store, met by issuing assets. */
@Entity
@Table(name = "biz_request")
public class EquipmentRequest extends OrganisationRecord {
    public enum Priority { LOW, NORMAL, URGENT }

    public enum Status { SUBMITTED, APPROVED, ORDERED, FULFILLED, DECLINED, CANCELLED }

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _requesterMembershipId = "requesterMembershipId";
    @Column(name = "requester_membership_id", nullable = false)
    private UUID requesterMembershipId;

    public static final String _branchId = "branchId";
    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    public static final String _categoryId = "categoryId";
    @Column(name = "category_id")
    private UUID categoryId;

    public static final String _item = "item";
    @Column(name = "item", nullable = false)
    private String item;

    public static final String _quantity = "quantity";
    @Column(name = "quantity", nullable = false)
    private int quantity;

    public static final String _reason = "reason";
    @Column(name = "reason")
    private String reason;

    public static final String _neededBy = "neededBy";
    @Column(name = "needed_by")
    private LocalDate neededBy;

    public static final String _priority = "priority";
    @Enumerated(EnumType.STRING)
    @Column(name = "priority", nullable = false)
    private Priority priority;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _decidedByMembershipId = "decidedByMembershipId";
    @Column(name = "decided_by_membership_id")
    private UUID decidedByMembershipId;

    public static final String _decidedAt = "decidedAt";
    @Column(name = "decided_at")
    private OffsetDateTime decidedAt;

    public static final String _decisionNote = "decisionNote";
    @Column(name = "decision_note")
    private String decisionNote;

    public static final String _orderedOn = "orderedOn";
    @Column(name = "ordered_on")
    private LocalDate orderedOn;

    public static final String _expectedOn = "expectedOn";
    @Column(name = "expected_on")
    private LocalDate expectedOn;

    public static final String _fulfilledAt = "fulfilledAt";
    @Column(name = "fulfilled_at")
    private OffsetDateTime fulfilledAt;

    public static final String _cancelledAt = "cancelledAt";
    @Column(name = "cancelled_at")
    private OffsetDateTime cancelledAt;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public UUID getRequesterMembershipId() {
        return requesterMembershipId;
    }

    public void setRequesterMembershipId(UUID requesterMembershipId) {
        this.requesterMembershipId = requesterMembershipId;
    }

    public UUID getBranchId() {
        return branchId;
    }

    public void setBranchId(UUID branchId) {
        this.branchId = branchId;
    }

    public UUID getCategoryId() {
        return categoryId;
    }

    public void setCategoryId(UUID categoryId) {
        this.categoryId = categoryId;
    }

    public String getItem() {
        return item;
    }

    public void setItem(String item) {
        this.item = item;
    }

    public int getQuantity() {
        return quantity;
    }

    public void setQuantity(int quantity) {
        this.quantity = quantity;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public LocalDate getNeededBy() {
        return neededBy;
    }

    public void setNeededBy(LocalDate neededBy) {
        this.neededBy = neededBy;
    }

    public Priority getPriority() {
        return priority;
    }

    public void setPriority(Priority priority) {
        this.priority = priority;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public UUID getDecidedByMembershipId() {
        return decidedByMembershipId;
    }

    public void setDecidedByMembershipId(UUID decidedByMembershipId) {
        this.decidedByMembershipId = decidedByMembershipId;
    }

    public OffsetDateTime getDecidedAt() {
        return decidedAt;
    }

    public void setDecidedAt(OffsetDateTime decidedAt) {
        this.decidedAt = decidedAt;
    }

    public String getDecisionNote() {
        return decisionNote;
    }

    public void setDecisionNote(String decisionNote) {
        this.decisionNote = decisionNote;
    }

    public LocalDate getOrderedOn() {
        return orderedOn;
    }

    public void setOrderedOn(LocalDate orderedOn) {
        this.orderedOn = orderedOn;
    }

    public LocalDate getExpectedOn() {
        return expectedOn;
    }

    public void setExpectedOn(LocalDate expectedOn) {
        this.expectedOn = expectedOn;
    }

    public OffsetDateTime getFulfilledAt() {
        return fulfilledAt;
    }

    public void setFulfilledAt(OffsetDateTime fulfilledAt) {
        this.fulfilledAt = fulfilledAt;
    }

    public OffsetDateTime getCancelledAt() {
        return cancelledAt;
    }

    public void setCancelledAt(OffsetDateTime cancelledAt) {
        this.cancelledAt = cancelledAt;
    }

    public static QueryBuilder<EquipmentRequest> query(EntityManager em) {
        return new QueryBuilder<>(em, EquipmentRequest.class);
    }
}
