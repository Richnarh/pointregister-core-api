package com.pointregister.agriculture.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** A field's season: the crop, its planting and harvest, and the yield expected and got. */
@Entity
@Table(name = "agr_season")
public class Season extends OrganisationRecord {
    public enum Status { PLANNED, PLANTED, HARVESTED, ABANDONED }

    public static final String _fieldId = "fieldId";
    @Column(name = "field_id", nullable = false)
    private UUID fieldId;

    public static final String _name = "name";
    @Column(name = "name", nullable = false)
    private String name;

    public static final String _crop = "crop";
    @Column(name = "crop")
    private String crop;

    public static final String _areaHectares = "areaHectares";
    @Column(name = "area_hectares")
    private BigDecimal areaHectares;

    public static final String _plantOn = "plantOn";
    @Column(name = "plant_on", nullable = false)
    private LocalDate plantOn;

    public static final String _harvestOn = "harvestOn";
    @Column(name = "harvest_on", nullable = false)
    private LocalDate harvestOn;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.PLANNED;

    public static final String _plantedOn = "plantedOn";
    @Column(name = "planted_on")
    private LocalDate plantedOn;

    public static final String _harvestedOn = "harvestedOn";
    @Column(name = "harvested_on")
    private LocalDate harvestedOn;

    public static final String _expectedYieldT = "expectedYieldT";
    @Column(name = "expected_yield_t")
    private BigDecimal expectedYieldT;

    public static final String _actualYieldT = "actualYieldT";
    @Column(name = "actual_yield_t")
    private BigDecimal actualYieldT;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getFieldId() {
        return fieldId;
    }

    public void setFieldId(UUID fieldId) {
        this.fieldId = fieldId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getCrop() {
        return crop;
    }

    public void setCrop(String crop) {
        this.crop = crop;
    }

    public BigDecimal getAreaHectares() {
        return areaHectares;
    }

    public void setAreaHectares(BigDecimal areaHectares) {
        this.areaHectares = areaHectares;
    }

    public LocalDate getPlantOn() {
        return plantOn;
    }

    public void setPlantOn(LocalDate plantOn) {
        this.plantOn = plantOn;
    }

    public LocalDate getHarvestOn() {
        return harvestOn;
    }

    public void setHarvestOn(LocalDate harvestOn) {
        this.harvestOn = harvestOn;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public LocalDate getPlantedOn() {
        return plantedOn;
    }

    public void setPlantedOn(LocalDate plantedOn) {
        this.plantedOn = plantedOn;
    }

    public LocalDate getHarvestedOn() {
        return harvestedOn;
    }

    public void setHarvestedOn(LocalDate harvestedOn) {
        this.harvestedOn = harvestedOn;
    }

    public BigDecimal getExpectedYieldT() {
        return expectedYieldT;
    }

    public void setExpectedYieldT(BigDecimal expectedYieldT) {
        this.expectedYieldT = expectedYieldT;
    }

    public BigDecimal getActualYieldT() {
        return actualYieldT;
    }

    public void setActualYieldT(BigDecimal actualYieldT) {
        this.actualYieldT = actualYieldT;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<Season> query(EntityManager em) {
        return new QueryBuilder<>(em, Season.class);
    }
}
