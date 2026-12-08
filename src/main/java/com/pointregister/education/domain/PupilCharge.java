package com.pointregister.education.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** What a pupil owes for something lost, damaged or late: open, paid or waived. */
@Entity
@Table(name = "edu_charge")
public class PupilCharge extends OrganisationRecord {
    public enum Kind { LOST, DAMAGED, LATE, OTHER }
    public enum Status { OPEN, PAID, WAIVED }

    public static final String _pupilId = "pupilId";
    @Column(name = "pupil_id", nullable = false)
    private UUID pupilId;

    public static final String _loanId = "loanId";
    @Column(name = "loan_id")
    private UUID loanId;

    public static final String _kind = "kind";
    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false)
    private Kind kind;

    public static final String _amount = "amount";
    @Column(name = "amount", nullable = false)
    private BigDecimal amount;

    public static final String _currency = "currency";
    @Column(name = "currency", nullable = false)
    private String currency;

    public static final String _description = "description";
    @Column(name = "description", nullable = false)
    private String description;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _paidOn = "paidOn";
    @Column(name = "paid_on")
    private LocalDate paidOn;

    public static final String _receiptReference = "receiptReference";
    @Column(name = "receipt_reference")
    private String receiptReference;

    public static final String _waivedReason = "waivedReason";
    @Column(name = "waived_reason")
    private String waivedReason;

    public static final String _closedByMembershipId = "closedByMembershipId";
    @Column(name = "closed_by_membership_id")
    private UUID closedByMembershipId;

    public static final String _closedAt = "closedAt";
    @Column(name = "closed_at")
    private OffsetDateTime closedAt;

    public UUID getPupilId() {
        return pupilId;
    }

    public void setPupilId(UUID pupilId) {
        this.pupilId = pupilId;
    }

    public UUID getLoanId() {
        return loanId;
    }

    public void setLoanId(UUID loanId) {
        this.loanId = loanId;
    }

    public Kind getKind() {
        return kind;
    }

    public void setKind(Kind kind) {
        this.kind = kind;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public LocalDate getPaidOn() {
        return paidOn;
    }

    public void setPaidOn(LocalDate paidOn) {
        this.paidOn = paidOn;
    }

    public String getReceiptReference() {
        return receiptReference;
    }

    public void setReceiptReference(String receiptReference) {
        this.receiptReference = receiptReference;
    }

    public String getWaivedReason() {
        return waivedReason;
    }

    public void setWaivedReason(String waivedReason) {
        this.waivedReason = waivedReason;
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

    public static QueryBuilder<PupilCharge> query(EntityManager em) {
        return new QueryBuilder<>(em, PupilCharge.class);
    }
}
