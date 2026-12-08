package com.pointregister.rental.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.util.UUID;

/** An asset's count on its return: pieces out, back, damaged and missing, and its condition. */
@Entity
@Table(name = "rnt_return_line")
public class ReturnLine extends OrganisationRecord {
    public enum Condition { GOOD, FAIR, POOR, BROKEN }

    public static final String _returnId = "returnId";
    @Column(name = "return_id", nullable = false)
    private UUID returnId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _quantityOut = "quantityOut";
    @Column(name = "quantity_out", nullable = false)
    private int quantityOut;

    public static final String _returned = "returned";
    @Column(name = "returned", nullable = false)
    private int returned;

    public static final String _damaged = "damaged";
    @Column(name = "damaged", nullable = false)
    private int damaged = 0;

    public static final String _missing = "missing";
    @Column(name = "missing", nullable = false)
    private int missing = 0;

    public static final String _condition = "condition";
    @Enumerated(EnumType.STRING)
    @Column(name = "condition")
    private Condition condition;

    public static final String _inspectionId = "inspectionId";
    @Column(name = "inspection_id")
    private UUID inspectionId;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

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

    public int getQuantityOut() {
        return quantityOut;
    }

    public void setQuantityOut(int quantityOut) {
        this.quantityOut = quantityOut;
    }

    public int getReturned() {
        return returned;
    }

    public void setReturned(int returned) {
        this.returned = returned;
    }

    public int getDamaged() {
        return damaged;
    }

    public void setDamaged(int damaged) {
        this.damaged = damaged;
    }

    public int getMissing() {
        return missing;
    }

    public void setMissing(int missing) {
        this.missing = missing;
    }

    public Condition getCondition() {
        return condition;
    }

    public void setCondition(Condition condition) {
        this.condition = condition;
    }

    public UUID getInspectionId() {
        return inspectionId;
    }

    public void setInspectionId(UUID inspectionId) {
        this.inspectionId = inspectionId;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<ReturnLine> query(EntityManager em) {
        return new QueryBuilder<>(em, ReturnLine.class);
    }
}
