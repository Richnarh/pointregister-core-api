package com.pointregister.construction.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** A contract or job: its code, client, site (a branch), dates, status and plant budget. */
@Entity
@Table(name = "con_project")
public class Project extends OrganisationRecord {
    public enum Status { PLANNED, ACTIVE, ON_HOLD, COMPLETED, CANCELLED }

    public static final String _branchId = "branchId";
    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    public static final String _code = "code";
    @Column(name = "code", nullable = false)
    private String code;

    public static final String _name = "name";
    @Column(name = "name", nullable = false)
    private String name;

    public static final String _clientName = "clientName";
    @Column(name = "client_name")
    private String clientName;

    public static final String _siteManager = "siteManager";
    @Column(name = "site_manager")
    private String siteManager;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _startsOn = "startsOn";
    @Column(name = "starts_on", nullable = false)
    private LocalDate startsOn;

    public static final String _endsOn = "endsOn";
    @Column(name = "ends_on")
    private LocalDate endsOn;

    public static final String _closedOn = "closedOn";
    @Column(name = "closed_on")
    private LocalDate closedOn;

    public static final String _plantBudget = "plantBudget";
    @Column(name = "plant_budget")
    private BigDecimal plantBudget;

    public static final String _currency = "currency";
    @Column(name = "currency", nullable = false)
    private String currency;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getBranchId() {
        return branchId;
    }

    public void setBranchId(UUID branchId) {
        this.branchId = branchId;
    }

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getClientName() {
        return clientName;
    }

    public void setClientName(String clientName) {
        this.clientName = clientName;
    }

    public String getSiteManager() {
        return siteManager;
    }

    public void setSiteManager(String siteManager) {
        this.siteManager = siteManager;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public LocalDate getStartsOn() {
        return startsOn;
    }

    public void setStartsOn(LocalDate startsOn) {
        this.startsOn = startsOn;
    }

    public LocalDate getEndsOn() {
        return endsOn;
    }

    public void setEndsOn(LocalDate endsOn) {
        this.endsOn = endsOn;
    }

    public LocalDate getClosedOn() {
        return closedOn;
    }

    public void setClosedOn(LocalDate closedOn) {
        this.closedOn = closedOn;
    }

    public BigDecimal getPlantBudget() {
        return plantBudget;
    }

    public void setPlantBudget(BigDecimal plantBudget) {
        this.plantBudget = plantBudget;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<Project> query(EntityManager em) {
        return new QueryBuilder<>(em, Project.class);
    }
}
