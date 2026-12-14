package com.pointregister.privacy.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * A request to the organisation, as controller, about personal data in its register (a custodian asking to see or
 * correct what is held about them). Logged, assigned and closed by those with {@code DATA_REQUEST_MANAGE}; due 40
 * days after it was received, 21 for an objection.
 */
@Entity
@Table(name = "data_request")
public class DataRequest extends OrganisationRecord {
    public enum Type { ACCESS, CORRECTION, DELETION, OBJECTION }

    public enum Status { OPEN, IN_PROGRESS, DONE, REFUSED }

    public enum Source { DIRECT, POINT_REGISTER }

    public static final String _requesterName = "requesterName";
    @Column(name = "requester_name", nullable = false)
    private String requesterName;

    @Column(name = "requester_contact")
    private String requesterContact;

    @Column(name = "requester_membership_id")
    private UUID requesterMembershipId;

    public static final String _type = "type";
    @Enumerated(EnumType.STRING)
    @Column(name = "type", nullable = false)
    private Type type;

    @Column(name = "details")
    private String details;

    @Enumerated(EnumType.STRING)
    @Column(name = "source", nullable = false)
    private Source source = Source.DIRECT;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.OPEN;

    public static final String _receivedAt = "receivedAt";
    @Column(name = "received_at", nullable = false)
    private OffsetDateTime receivedAt;

    public static final String _dueAt = "dueAt";
    @Column(name = "due_at", nullable = false)
    private OffsetDateTime dueAt;

    public static final String _assignedMembershipId = "assignedMembershipId";
    @Column(name = "assigned_membership_id")
    private UUID assignedMembershipId;

    @Column(name = "closed_at")
    private OffsetDateTime closedAt;

    @Column(name = "outcome")
    private String outcome;

    public static QueryBuilder<DataRequest> query(EntityManager em) {
        return new QueryBuilder<>(em, DataRequest.class);
    }

    public boolean isOpen() {
        return status == Status.OPEN || status == Status.IN_PROGRESS;
    }

    public String getRequesterName() { return requesterName; }
    public void setRequesterName(String requesterName) { this.requesterName = requesterName; }
    public String getRequesterContact() { return requesterContact; }
    public void setRequesterContact(String requesterContact) { this.requesterContact = requesterContact; }
    public UUID getRequesterMembershipId() { return requesterMembershipId; }
    public void setRequesterMembershipId(UUID requesterMembershipId) { this.requesterMembershipId = requesterMembershipId; }
    public Type getType() { return type; }
    public void setType(Type type) { this.type = type; }
    public String getDetails() { return details; }
    public void setDetails(String details) { this.details = details; }
    public Source getSource() { return source; }
    public void setSource(Source source) { this.source = source; }
    public Status getStatus() { return status; }
    public void setStatus(Status status) { this.status = status; }
    public OffsetDateTime getReceivedAt() { return receivedAt; }
    public void setReceivedAt(OffsetDateTime receivedAt) { this.receivedAt = receivedAt; }
    public OffsetDateTime getDueAt() { return dueAt; }
    public void setDueAt(OffsetDateTime dueAt) { this.dueAt = dueAt; }
    public UUID getAssignedMembershipId() { return assignedMembershipId; }
    public void setAssignedMembershipId(UUID assignedMembershipId) { this.assignedMembershipId = assignedMembershipId; }
    public OffsetDateTime getClosedAt() { return closedAt; }
    public void setClosedAt(OffsetDateTime closedAt) { this.closedAt = closedAt; }
    public String getOutcome() { return outcome; }
    public void setOutcome(String outcome) { this.outcome = outcome; }
}
