package com.pointregister.religious.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A payment for a hire (a booking), with its receipt number. */
@Entity
@Table(name = "rel_rental_payment")
public class RentalPayment extends OrganisationRecord {
    public enum Method { CASH, MOBILE_MONEY, BANK, CHEQUE }

    public static final String _bookingId = "bookingId";
    @Column(name = "booking_id", nullable = false)
    private UUID bookingId;

    public static final String _receiptNumber = "receiptNumber";
    @Column(name = "receipt_number", nullable = false)
    private String receiptNumber;

    public static final String _amount = "amount";
    @Column(name = "amount", nullable = false)
    private BigDecimal amount;

    public static final String _paidOn = "paidOn";
    @Column(name = "paid_on", nullable = false)
    private LocalDate paidOn;

    public static final String _method = "method";
    @Enumerated(EnumType.STRING)
    @Column(name = "method", nullable = false)
    private Method method;

    public static final String _payer = "payer";
    @Column(name = "payer")
    private String payer;

    public static final String _reference = "reference";
    @Column(name = "reference")
    private String reference;

    public UUID getBookingId() {
        return bookingId;
    }

    public void setBookingId(UUID bookingId) {
        this.bookingId = bookingId;
    }

    public String getReceiptNumber() {
        return receiptNumber;
    }

    public void setReceiptNumber(String receiptNumber) {
        this.receiptNumber = receiptNumber;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public LocalDate getPaidOn() {
        return paidOn;
    }

    public void setPaidOn(LocalDate paidOn) {
        this.paidOn = paidOn;
    }

    public Method getMethod() {
        return method;
    }

    public void setMethod(Method method) {
        this.method = method;
    }

    public String getPayer() {
        return payer;
    }

    public void setPayer(String payer) {
        this.payer = payer;
    }

    public String getReference() {
        return reference;
    }

    public void setReference(String reference) {
        this.reference = reference;
    }

    public static QueryBuilder<RentalPayment> query(EntityManager em) {
        return new QueryBuilder<>(em, RentalPayment.class);
    }
}
