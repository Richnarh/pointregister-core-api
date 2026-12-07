package com.pointregister.telecom.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** What is to be done about a device whose vendor support ends: the decision, when, the budget, and when it was done. */
@Entity
@Table(name = "eol_plan")
public class EolPlan extends OrganisationRecord {
    public enum Decision { REPLACE, EXTEND_SUPPORT, RETIRE, ACCEPT_RISK }

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _decision = "decision";
    @Enumerated(EnumType.STRING)
    @Column(name = "decision", nullable = false)
    private Decision decision;

    public static final String _plannedOn = "plannedOn";
    @Column(name = "planned_on")
    private LocalDate plannedOn;

    public static final String _budget = "budget";
    @Column(name = "budget")
    private BigDecimal budget;

    public static final String _extendedUntil = "extendedUntil";
    @Column(name = "extended_until")
    private LocalDate extendedUntil;

    public static final String _replacementAssetId = "replacementAssetId";
    @Column(name = "replacement_asset_id")
    private UUID replacementAssetId;

    public static final String _doneAt = "doneAt";
    @Column(name = "done_at")
    private OffsetDateTime doneAt;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public Decision getDecision() {
        return decision;
    }

    public void setDecision(Decision decision) {
        this.decision = decision;
    }

    public LocalDate getPlannedOn() {
        return plannedOn;
    }

    public void setPlannedOn(LocalDate plannedOn) {
        this.plannedOn = plannedOn;
    }

    public BigDecimal getBudget() {
        return budget;
    }

    public void setBudget(BigDecimal budget) {
        this.budget = budget;
    }

    public LocalDate getExtendedUntil() {
        return extendedUntil;
    }

    public void setExtendedUntil(LocalDate extendedUntil) {
        this.extendedUntil = extendedUntil;
    }

    public UUID getReplacementAssetId() {
        return replacementAssetId;
    }

    public void setReplacementAssetId(UUID replacementAssetId) {
        this.replacementAssetId = replacementAssetId;
    }

    public OffsetDateTime getDoneAt() {
        return doneAt;
    }

    public void setDoneAt(OffsetDateTime doneAt) {
        this.doneAt = doneAt;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<EolPlan> query(EntityManager em) {
        return new QueryBuilder<>(em, EolPlan.class);
    }
}
