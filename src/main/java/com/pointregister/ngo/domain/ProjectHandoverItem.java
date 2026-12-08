package com.pointregister.ngo.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.util.UUID;

/** An asset of a handover, with its condition on the day. */
@Entity
@Table(name = "project_handover_item")
public class ProjectHandoverItem extends OrganisationRecord {
    public static final String _handoverId = "handoverId";
    @Column(name = "handover_id", nullable = false)
    private UUID handoverId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _condition = "condition";
    @Column(name = "condition")
    private String condition;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getHandoverId() {
        return handoverId;
    }

    public void setHandoverId(UUID handoverId) {
        this.handoverId = handoverId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public String getCondition() {
        return condition;
    }

    public void setCondition(String condition) {
        this.condition = condition;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<ProjectHandoverItem> query(EntityManager em) {
        return new QueryBuilder<>(em, ProjectHandoverItem.class);
    }
}
