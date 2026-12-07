package com.pointregister.telecom.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** Equipment installed at a customer's premises, its contract, and whether it came back. */
@Entity
@Table(name = "cpe_install")
public class CpeInstall extends OrganisationRecord {
    public enum Status { INSTALLED, RECOVERY_DUE, RECOVERED, LOST }

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _branchId = "branchId";
    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    public static final String _customerAccount = "customerAccount";
    @Column(name = "customer_account", nullable = false)
    private String customerAccount;

    public static final String _customerName = "customerName";
    @Column(name = "customer_name", nullable = false)
    private String customerName;

    public static final String _customerPhone = "customerPhone";
    @Column(name = "customer_phone")
    private String customerPhone;

    public static final String _address = "address";
    @Column(name = "address", nullable = false)
    private String address;

    public static final String _lat = "lat";
    @Column(name = "lat")
    private BigDecimal lat;

    public static final String _lng = "lng";
    @Column(name = "lng")
    private BigDecimal lng;

    public static final String _installedOn = "installedOn";
    @Column(name = "installed_on", nullable = false)
    private LocalDate installedOn;

    public static final String _contractEnd = "contractEnd";
    @Column(name = "contract_end")
    private LocalDate contractEnd;

    public static final String _technician = "technician";
    @Column(name = "technician")
    private String technician;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _recoveryReason = "recoveryReason";
    @Column(name = "recovery_reason")
    private String recoveryReason;

    public static final String _recoveryDue = "recoveryDue";
    @Column(name = "recovery_due")
    private LocalDate recoveryDue;

    public static final String _closedOn = "closedOn";
    @Column(name = "closed_on")
    private LocalDate closedOn;

    public static final String _outcomeNote = "outcomeNote";
    @Column(name = "outcome_note")
    private String outcomeNote;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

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

    public String getCustomerAccount() {
        return customerAccount;
    }

    public void setCustomerAccount(String customerAccount) {
        this.customerAccount = customerAccount;
    }

    public String getCustomerName() {
        return customerName;
    }

    public void setCustomerName(String customerName) {
        this.customerName = customerName;
    }

    public String getCustomerPhone() {
        return customerPhone;
    }

    public void setCustomerPhone(String customerPhone) {
        this.customerPhone = customerPhone;
    }

    public String getAddress() {
        return address;
    }

    public void setAddress(String address) {
        this.address = address;
    }

    public BigDecimal getLat() {
        return lat;
    }

    public void setLat(BigDecimal lat) {
        this.lat = lat;
    }

    public BigDecimal getLng() {
        return lng;
    }

    public void setLng(BigDecimal lng) {
        this.lng = lng;
    }

    public LocalDate getInstalledOn() {
        return installedOn;
    }

    public void setInstalledOn(LocalDate installedOn) {
        this.installedOn = installedOn;
    }

    public LocalDate getContractEnd() {
        return contractEnd;
    }

    public void setContractEnd(LocalDate contractEnd) {
        this.contractEnd = contractEnd;
    }

    public String getTechnician() {
        return technician;
    }

    public void setTechnician(String technician) {
        this.technician = technician;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public String getRecoveryReason() {
        return recoveryReason;
    }

    public void setRecoveryReason(String recoveryReason) {
        this.recoveryReason = recoveryReason;
    }

    public LocalDate getRecoveryDue() {
        return recoveryDue;
    }

    public void setRecoveryDue(LocalDate recoveryDue) {
        this.recoveryDue = recoveryDue;
    }

    public LocalDate getClosedOn() {
        return closedOn;
    }

    public void setClosedOn(LocalDate closedOn) {
        this.closedOn = closedOn;
    }

    public String getOutcomeNote() {
        return outcomeNote;
    }

    public void setOutcomeNote(String outcomeNote) {
        this.outcomeNote = outcomeNote;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<CpeInstall> query(EntityManager em) {
        return new QueryBuilder<>(em, CpeInstall.class);
    }
}
