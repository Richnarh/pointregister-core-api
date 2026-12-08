package com.pointregister.rental.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** A charge to the hirer of a booking: damaged or missing pieces, a late return, cleaning or other. */
@Entity
@Table(name = "rnt_charge")
public class RentalCharge extends OrganisationRecord {
    public enum Kind { DAMAGED, MISSING, LATE_RETURN, CLEANING, OTHER }

    /** OPEN, then INVOICED, DEDUCTED (taken from the deposit) or WAIVED; INVOICED, then PAID or WAIVED. */
    public enum Status { OPEN, INVOICED, DEDUCTED, PAID, WAIVED }

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _bookingId = "bookingId";
    @Column(name = "booking_id", nullable = false)
    private UUID bookingId;

    public static final String _returnId = "returnId";
    @Column(name = "return_id")
    private UUID returnId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id")
    private UUID assetId;

    public static final String _kind = "kind";
    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false)
    private Kind kind;

    public static final String _quantity = "quantity";
    @Column(name = "quantity", nullable = false)
    private int quantity = 1;

    public static final String _unitAmount = "unitAmount";
    @Column(name = "unit_amount", nullable = false)
    private BigDecimal unitAmount;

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
    private Status status = Status.OPEN;

    public static final String _invoicedOn = "invoicedOn";
    @Column(name = "invoiced_on")
    private LocalDate invoicedOn;

    public static final String _settledOn = "settledOn";
    @Column(name = "settled_on")
    private LocalDate settledOn;

    public static final String _receiptReference = "receiptReference";
    @Column(name = "receipt_reference")
    private String receiptReference;

    public static final String _waivedReason = "waivedReason";
    @Column(name = "waived_reason")
    private String waivedReason;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public UUID getBookingId() {
        return bookingId;
    }

    public void setBookingId(UUID bookingId) {
        this.bookingId = bookingId;
    }

    public UUID getReturnId() {
        return returnId;
    }

    public void setReturnId(UUID returnId) {
        this.returnId = returnId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public Kind getKind() {
        return kind;
    }

    public void setKind(Kind kind) {
        this.kind = kind;
    }

    public int getQuantity() {
        return quantity;
    }

    public void setQuantity(int quantity) {
        this.quantity = quantity;
    }

    public BigDecimal getUnitAmount() {
        return unitAmount;
    }

    public void setUnitAmount(BigDecimal unitAmount) {
        this.unitAmount = unitAmount;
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

    public LocalDate getInvoicedOn() {
        return invoicedOn;
    }

    public void setInvoicedOn(LocalDate invoicedOn) {
        this.invoicedOn = invoicedOn;
    }

    public LocalDate getSettledOn() {
        return settledOn;
    }

    public void setSettledOn(LocalDate settledOn) {
        this.settledOn = settledOn;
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

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<RentalCharge> query(EntityManager em) {
        return new QueryBuilder<>(em, RentalCharge.class);
    }
}
