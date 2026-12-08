package com.pointregister.hospitality.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** A change to a linen lot's count: a count, a discard, a purchase or linen a guest damaged. */
@Entity
@Table(name = "htl_stock_entry")
public class StockEntry extends OrganisationRecord {
    public enum Kind { COUNT, DISCARD, PURCHASE, DAMAGED }

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _kind = "kind";
    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false)
    private Kind kind;

    public static final String _entryOn = "entryOn";
    @Column(name = "entry_on", nullable = false)
    private LocalDate entryOn;

    public static final String _quantityBefore = "quantityBefore";
    @Column(name = "quantity_before", nullable = false)
    private int quantityBefore;

    public static final String _quantityAfter = "quantityAfter";
    @Column(name = "quantity_after", nullable = false)
    private int quantityAfter;

    public static final String _damageId = "damageId";
    @Column(name = "damage_id")
    private UUID damageId;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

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

    public LocalDate getEntryOn() {
        return entryOn;
    }

    public void setEntryOn(LocalDate entryOn) {
        this.entryOn = entryOn;
    }

    public int getQuantityBefore() {
        return quantityBefore;
    }

    public void setQuantityBefore(int quantityBefore) {
        this.quantityBefore = quantityBefore;
    }

    public int getQuantityAfter() {
        return quantityAfter;
    }

    public void setQuantityAfter(int quantityAfter) {
        this.quantityAfter = quantityAfter;
    }

    public UUID getDamageId() {
        return damageId;
    }

    public void setDamageId(UUID damageId) {
        this.damageId = damageId;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<StockEntry> query(EntityManager em) {
        return new QueryBuilder<>(em, StockEntry.class);
    }
}
