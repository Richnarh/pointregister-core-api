package com.pointregister.construction.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** A day's log of an asset or a hired machine: hours worked, idle and broken down. */
@Entity
@Table(name = "con_plant_log")
public class PlantLog extends OrganisationRecord {
    public static final String _assetId = "assetId";
    @Column(name = "asset_id")
    private UUID assetId;

    public static final String _hireId = "hireId";
    @Column(name = "hire_id")
    private UUID hireId;

    public static final String _projectId = "projectId";
    @Column(name = "project_id")
    private UUID projectId;

    public static final String _logDate = "logDate";
    @Column(name = "log_date", nullable = false)
    private LocalDate logDate;

    public static final String _workedHours = "workedHours";
    @Column(name = "worked_hours", nullable = false)
    private BigDecimal workedHours;

    public static final String _idleHours = "idleHours";
    @Column(name = "idle_hours", nullable = false)
    private BigDecimal idleHours;

    public static final String _downHours = "downHours";
    @Column(name = "down_hours", nullable = false)
    private BigDecimal downHours;

    public static final String _operatorName = "operatorName";
    @Column(name = "operator_name")
    private String operatorName;

    public static final String _meterReading = "meterReading";
    @Column(name = "meter_reading")
    private BigDecimal meterReading;

    public static final String _fuelLitres = "fuelLitres";
    @Column(name = "fuel_litres")
    private BigDecimal fuelLitres;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public UUID getHireId() {
        return hireId;
    }

    public void setHireId(UUID hireId) {
        this.hireId = hireId;
    }

    public UUID getProjectId() {
        return projectId;
    }

    public void setProjectId(UUID projectId) {
        this.projectId = projectId;
    }

    public LocalDate getLogDate() {
        return logDate;
    }

    public void setLogDate(LocalDate logDate) {
        this.logDate = logDate;
    }

    public BigDecimal getWorkedHours() {
        return workedHours;
    }

    public void setWorkedHours(BigDecimal workedHours) {
        this.workedHours = workedHours;
    }

    public BigDecimal getIdleHours() {
        return idleHours;
    }

    public void setIdleHours(BigDecimal idleHours) {
        this.idleHours = idleHours;
    }

    public BigDecimal getDownHours() {
        return downHours;
    }

    public void setDownHours(BigDecimal downHours) {
        this.downHours = downHours;
    }

    public String getOperatorName() {
        return operatorName;
    }

    public void setOperatorName(String operatorName) {
        this.operatorName = operatorName;
    }

    public BigDecimal getMeterReading() {
        return meterReading;
    }

    public void setMeterReading(BigDecimal meterReading) {
        this.meterReading = meterReading;
    }

    public BigDecimal getFuelLitres() {
        return fuelLitres;
    }

    public void setFuelLitres(BigDecimal fuelLitres) {
        this.fuelLitres = fuelLitres;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<PlantLog> query(EntityManager em) {
        return new QueryBuilder<>(em, PlantLog.class);
    }
}
