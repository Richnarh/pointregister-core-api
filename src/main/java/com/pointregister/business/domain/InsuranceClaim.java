package com.pointregister.business.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** A claim on a policy for an asset's damage or loss. */
@Entity
@Table(name = "biz_claim")
public class InsuranceClaim extends OrganisationRecord {
    public enum Kind { DAMAGE, THEFT, LOSS, FIRE, ACCIDENT, OTHER }

    public enum Status { LODGED, UNDER_ASSESSMENT, APPROVED, REJECTED, SETTLED, WITHDRAWN }

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _policyId = "policyId";
    @Column(name = "policy_id", nullable = false)
    private UUID policyId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _incidentOn = "incidentOn";
    @Column(name = "incident_on", nullable = false)
    private LocalDate incidentOn;

    public static final String _kind = "kind";
    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false)
    private Kind kind;

    public static final String _description = "description";
    @Column(name = "description", nullable = false)
    private String description;

    public static final String _policeReport = "policeReport";
    @Column(name = "police_report")
    private String policeReport;

    public static final String _amountClaimed = "amountClaimed";
    @Column(name = "amount_claimed", nullable = false)
    private BigDecimal amountClaimed;

    public static final String _currency = "currency";
    @Column(name = "currency", nullable = false)
    private String currency;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _lodgedOn = "lodgedOn";
    @Column(name = "lodged_on", nullable = false)
    private LocalDate lodgedOn;

    public static final String _approvedAmount = "approvedAmount";
    @Column(name = "approved_amount")
    private BigDecimal approvedAmount;

    public static final String _settledAmount = "settledAmount";
    @Column(name = "settled_amount")
    private BigDecimal settledAmount;

    public static final String _settledOn = "settledOn";
    @Column(name = "settled_on")
    private LocalDate settledOn;

    public static final String _insurerReference = "insurerReference";
    @Column(name = "insurer_reference")
    private String insurerReference;

    public static final String _rejectionReason = "rejectionReason";
    @Column(name = "rejection_reason")
    private String rejectionReason;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public UUID getPolicyId() {
        return policyId;
    }

    public void setPolicyId(UUID policyId) {
        this.policyId = policyId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public LocalDate getIncidentOn() {
        return incidentOn;
    }

    public void setIncidentOn(LocalDate incidentOn) {
        this.incidentOn = incidentOn;
    }

    public Kind getKind() {
        return kind;
    }

    public void setKind(Kind kind) {
        this.kind = kind;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getPoliceReport() {
        return policeReport;
    }

    public void setPoliceReport(String policeReport) {
        this.policeReport = policeReport;
    }

    public BigDecimal getAmountClaimed() {
        return amountClaimed;
    }

    public void setAmountClaimed(BigDecimal amountClaimed) {
        this.amountClaimed = amountClaimed;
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

    public LocalDate getLodgedOn() {
        return lodgedOn;
    }

    public void setLodgedOn(LocalDate lodgedOn) {
        this.lodgedOn = lodgedOn;
    }

    public BigDecimal getApprovedAmount() {
        return approvedAmount;
    }

    public void setApprovedAmount(BigDecimal approvedAmount) {
        this.approvedAmount = approvedAmount;
    }

    public BigDecimal getSettledAmount() {
        return settledAmount;
    }

    public void setSettledAmount(BigDecimal settledAmount) {
        this.settledAmount = settledAmount;
    }

    public LocalDate getSettledOn() {
        return settledOn;
    }

    public void setSettledOn(LocalDate settledOn) {
        this.settledOn = settledOn;
    }

    public String getInsurerReference() {
        return insurerReference;
    }

    public void setInsurerReference(String insurerReference) {
        this.insurerReference = insurerReference;
    }

    public String getRejectionReason() {
        return rejectionReason;
    }

    public void setRejectionReason(String rejectionReason) {
        this.rejectionReason = rejectionReason;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<InsuranceClaim> query(EntityManager em) {
        return new QueryBuilder<>(em, InsuranceClaim.class);
    }
}
