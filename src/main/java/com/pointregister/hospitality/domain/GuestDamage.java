package com.pointregister.hospitality.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** Damage a guest did in a room and its charge to the guest. */
@Entity
@Table(name = "htl_damage")
public class GuestDamage extends OrganisationRecord {
    public enum Status { OPEN, CHARGED, PAID, WAIVED }

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _roomId = "roomId";
    @Column(name = "room_id", nullable = false)
    private UUID roomId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id")
    private UUID assetId;

    public static final String _damageReportId = "damageReportId";
    @Column(name = "damage_report_id")
    private UUID damageReportId;

    public static final String _quantity = "quantity";
    @Column(name = "quantity")
    private Integer quantity;

    public static final String _guestName = "guestName";
    @Column(name = "guest_name", nullable = false)
    private String guestName;

    public static final String _stayReference = "stayReference";
    @Column(name = "stay_reference")
    private String stayReference;

    public static final String _foundOn = "foundOn";
    @Column(name = "found_on", nullable = false)
    private LocalDate foundOn;

    public static final String _description = "description";
    @Column(name = "description", nullable = false)
    private String description;

    public static final String _amount = "amount";
    @Column(name = "amount", nullable = false)
    private BigDecimal amount;

    public static final String _currency = "currency";
    @Column(name = "currency", nullable = false)
    private String currency;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.OPEN;

    public static final String _chargedOn = "chargedOn";
    @Column(name = "charged_on")
    private LocalDate chargedOn;

    public static final String _paidOn = "paidOn";
    @Column(name = "paid_on")
    private LocalDate paidOn;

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

    public UUID getRoomId() {
        return roomId;
    }

    public void setRoomId(UUID roomId) {
        this.roomId = roomId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public UUID getDamageReportId() {
        return damageReportId;
    }

    public void setDamageReportId(UUID damageReportId) {
        this.damageReportId = damageReportId;
    }

    public Integer getQuantity() {
        return quantity;
    }

    public void setQuantity(Integer quantity) {
        this.quantity = quantity;
    }

    public String getGuestName() {
        return guestName;
    }

    public void setGuestName(String guestName) {
        this.guestName = guestName;
    }

    public String getStayReference() {
        return stayReference;
    }

    public void setStayReference(String stayReference) {
        this.stayReference = stayReference;
    }

    public LocalDate getFoundOn() {
        return foundOn;
    }

    public void setFoundOn(LocalDate foundOn) {
        this.foundOn = foundOn;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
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

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public LocalDate getChargedOn() {
        return chargedOn;
    }

    public void setChargedOn(LocalDate chargedOn) {
        this.chargedOn = chargedOn;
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

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<GuestDamage> query(EntityManager em) {
        return new QueryBuilder<>(em, GuestDamage.class);
    }
}
