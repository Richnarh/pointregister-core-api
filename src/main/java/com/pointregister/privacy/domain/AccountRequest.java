package com.pointregister.privacy.domain;

import com.pointregister.entities.BaseModel;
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
 * A person's request about their own account data, where Point Register is the controller (access, correction,
 * deletion, objection, stopping product news). Platform staff answer it on the platform console; the requester's
 * email and name are kept as they were, as the console cannot read {@code app_user}.
 */
@Entity
@Table(name = "account_request")
public class AccountRequest extends BaseModel {
    public enum Type { ACCESS, CORRECTION, DELETION, OBJECTION, MARKETING_OPT_OUT }

    public enum Status { OPEN, IN_PROGRESS, DONE, REFUSED }

    public static final String _userId = "userId";
    @Column(name = "user_id", nullable = false, updatable = false)
    private UUID userId;

    @Column(name = "requester_email", nullable = false, updatable = false, columnDefinition = "citext")
    private String requesterEmail;

    @Column(name = "requester_name", updatable = false)
    private String requesterName;

    @Enumerated(EnumType.STRING)
    @Column(name = "type", nullable = false, updatable = false)
    private Type type;

    @Column(name = "details", updatable = false)
    private String details;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.OPEN;

    @Column(name = "due_at", nullable = false, updatable = false)
    private OffsetDateTime dueAt;

    @Column(name = "handled_by")
    private String handledBy;

    @Column(name = "closed_at")
    private OffsetDateTime closedAt;

    @Column(name = "outcome")
    private String outcome;

    public static QueryBuilder<AccountRequest> query(EntityManager em) {
        return new QueryBuilder<>(em, AccountRequest.class);
    }

    public UUID getUserId() { return userId; }
    public void setUserId(UUID userId) { this.userId = userId; }
    public String getRequesterEmail() { return requesterEmail; }
    public void setRequesterEmail(String requesterEmail) { this.requesterEmail = requesterEmail; }
    public String getRequesterName() { return requesterName; }
    public void setRequesterName(String requesterName) { this.requesterName = requesterName; }
    public Type getType() { return type; }
    public void setType(Type type) { this.type = type; }
    public String getDetails() { return details; }
    public void setDetails(String details) { this.details = details; }
    public Status getStatus() { return status; }
    public void setStatus(Status status) { this.status = status; }
    public OffsetDateTime getDueAt() { return dueAt; }
    public void setDueAt(OffsetDateTime dueAt) { this.dueAt = dueAt; }
    public String getHandledBy() { return handledBy; }
    public void setHandledBy(String handledBy) { this.handledBy = handledBy; }
    public OffsetDateTime getClosedAt() { return closedAt; }
    public void setClosedAt(OffsetDateTime closedAt) { this.closedAt = closedAt; }
    public String getOutcome() { return outcome; }
    public void setOutcome(String outcome) { this.outcome = outcome; }
}
