package com.pointregister.construction.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** Plant hired in from a supplier: its rate, on hire from a day, expected off hire and off hired. */
@Entity
@Table(name = "con_hire")
public class PlantHire extends OrganisationRecord {
    public enum RateUnit { DAY, WEEK, MONTH }
    public enum Status { ON_HIRE, OFF_HIRED }

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _supplierId = "supplierId";
    @Column(name = "supplier_id", nullable = false)
    private UUID supplierId;

    public static final String _branchId = "branchId";
    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    public static final String _projectId = "projectId";
    @Column(name = "project_id")
    private UUID projectId;

    public static final String _description = "description";
    @Column(name = "description", nullable = false)
    private String description;

    public static final String _plantType = "plantType";
    @Column(name = "plant_type")
    private String plantType;

    public static final String _supplierReference = "supplierReference";
    @Column(name = "supplier_reference")
    private String supplierReference;

    public static final String _rate = "rate";
    @Column(name = "rate", nullable = false)
    private BigDecimal rate;

    public static final String _rateUnit = "rateUnit";
    @Enumerated(EnumType.STRING)
    @Column(name = "rate_unit", nullable = false)
    private RateUnit rateUnit;

    public static final String _currency = "currency";
    @Column(name = "currency", nullable = false)
    private String currency;

    public static final String _onHireOn = "onHireOn";
    @Column(name = "on_hire_on", nullable = false)
    private LocalDate onHireOn;

    public static final String _expectedOffHireOn = "expectedOffHireOn";
    @Column(name = "expected_off_hire_on")
    private LocalDate expectedOffHireOn;

    public static final String _offHiredOn = "offHiredOn";
    @Column(name = "off_hired_on")
    private LocalDate offHiredOn;

    public static final String _offHireReference = "offHireReference";
    @Column(name = "off_hire_reference")
    private String offHireReference;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public UUID getSupplierId() {
        return supplierId;
    }

    public void setSupplierId(UUID supplierId) {
        this.supplierId = supplierId;
    }

    public UUID getBranchId() {
        return branchId;
    }

    public void setBranchId(UUID branchId) {
        this.branchId = branchId;
    }

    public UUID getProjectId() {
        return projectId;
    }

    public void setProjectId(UUID projectId) {
        this.projectId = projectId;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getPlantType() {
        return plantType;
    }

    public void setPlantType(String plantType) {
        this.plantType = plantType;
    }

    public String getSupplierReference() {
        return supplierReference;
    }

    public void setSupplierReference(String supplierReference) {
        this.supplierReference = supplierReference;
    }

    public BigDecimal getRate() {
        return rate;
    }

    public void setRate(BigDecimal rate) {
        this.rate = rate;
    }

    public RateUnit getRateUnit() {
        return rateUnit;
    }

    public void setRateUnit(RateUnit rateUnit) {
        this.rateUnit = rateUnit;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public LocalDate getOnHireOn() {
        return onHireOn;
    }

    public void setOnHireOn(LocalDate onHireOn) {
        this.onHireOn = onHireOn;
    }

    public LocalDate getExpectedOffHireOn() {
        return expectedOffHireOn;
    }

    public void setExpectedOffHireOn(LocalDate expectedOffHireOn) {
        this.expectedOffHireOn = expectedOffHireOn;
    }

    public LocalDate getOffHiredOn() {
        return offHiredOn;
    }

    public void setOffHiredOn(LocalDate offHiredOn) {
        this.offHiredOn = offHiredOn;
    }

    public String getOffHireReference() {
        return offHireReference;
    }

    public void setOffHireReference(String offHireReference) {
        this.offHireReference = offHireReference;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<PlantHire> query(EntityManager em) {
        return new QueryBuilder<>(em, PlantHire.class);
    }
}
