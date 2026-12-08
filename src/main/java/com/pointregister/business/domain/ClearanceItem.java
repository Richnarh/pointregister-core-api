package com.pointregister.business.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

/** An asset a leaver held, and what became of it. */
@Entity
@Table(name = "biz_clearance_item")
public class ClearanceItem extends OrganisationRecord {
    public enum Outcome { RETURNED, REASSIGNED, LOST }

    public static final String _clearanceId = "clearanceId";
    @Column(name = "clearance_id", nullable = false)
    private UUID clearanceId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _custodyKind = "custodyKind";
    @Column(name = "custody_kind")
    private String custodyKind;

    public static final String _outcome = "outcome";
    @Enumerated(EnumType.STRING)
    @Column(name = "outcome")
    private Outcome outcome;

    public static final String _resolvedAt = "resolvedAt";
    @Column(name = "resolved_at")
    private OffsetDateTime resolvedAt;

    public static final String _condition = "condition";
    @Column(name = "condition")
    private String condition;

    public static final String _toMembershipId = "toMembershipId";
    @Column(name = "to_membership_id")
    private UUID toMembershipId;

    public static final String _chargeAmount = "chargeAmount";
    @Column(name = "charge_amount")
    private BigDecimal chargeAmount;

    public static final String _currency = "currency";
    @Column(name = "currency")
    private String currency;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getClearanceId() {
        return clearanceId;
    }

    public void setClearanceId(UUID clearanceId) {
        this.clearanceId = clearanceId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public String getCustodyKind() {
        return custodyKind;
    }

    public void setCustodyKind(String custodyKind) {
        this.custodyKind = custodyKind;
    }

    public Outcome getOutcome() {
        return outcome;
    }

    public void setOutcome(Outcome outcome) {
        this.outcome = outcome;
    }

    public OffsetDateTime getResolvedAt() {
        return resolvedAt;
    }

    public void setResolvedAt(OffsetDateTime resolvedAt) {
        this.resolvedAt = resolvedAt;
    }

    public String getCondition() {
        return condition;
    }

    public void setCondition(String condition) {
        this.condition = condition;
    }

    public UUID getToMembershipId() {
        return toMembershipId;
    }

    public void setToMembershipId(UUID toMembershipId) {
        this.toMembershipId = toMembershipId;
    }

    public BigDecimal getChargeAmount() {
        return chargeAmount;
    }

    public void setChargeAmount(BigDecimal chargeAmount) {
        this.chargeAmount = chargeAmount;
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

    public static QueryBuilder<ClearanceItem> query(EntityManager em) {
        return new QueryBuilder<>(em, ClearanceItem.class);
    }
}
