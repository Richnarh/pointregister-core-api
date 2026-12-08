package com.pointregister.billing.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** A credit the platform gave against a paid invoice; used on the next invoices. */
@Entity
@Table(name = "credit_note")
public class CreditNote extends OrganisationRecord {
    public static final String _invoiceId = "invoiceId";
    @Column(name = "invoice_id", nullable = false)
    private UUID invoiceId;

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _amount = "amount";
    @Column(name = "amount", nullable = false)
    private BigDecimal amount;

    public static final String _currency = "currency";
    @Column(name = "currency", nullable = false)
    private String currency;

    public static final String _reason = "reason";
    @Column(name = "reason", nullable = false)
    private String reason;

    public static final String _issuedBy = "issuedBy";
    @Column(name = "issued_by")
    private String issuedBy;

    public UUID getInvoiceId() {
        return invoiceId;
    }

    public void setInvoiceId(UUID invoiceId) {
        this.invoiceId = invoiceId;
    }

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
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

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason;
    }

    public String getIssuedBy() {
        return issuedBy;
    }

    public void setIssuedBy(String issuedBy) {
        this.issuedBy = issuedBy;
    }

    public static QueryBuilder<CreditNote> query(EntityManager em) {
        return new QueryBuilder<>(em, CreditNote.class);
    }
}
