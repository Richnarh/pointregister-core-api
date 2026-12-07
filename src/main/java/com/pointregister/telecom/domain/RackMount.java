package com.pointregister.telecom.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.OffsetDateTime;
import java.util.UUID;

/** An item mounted in a rack: units {@code unitFrom} up, {@code units} tall, on a face, from when to when. */
@Entity
@Table(name = "rack_mount")
public class RackMount extends OrganisationRecord {
    public enum Face { FRONT, REAR, FULL }

    public static final String _rackId = "rackId";
    @Column(name = "rack_id", nullable = false)
    private UUID rackId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _unitFrom = "unitFrom";
    @Column(name = "unit_from", nullable = false)
    private int unitFrom;

    public static final String _units = "units";
    @Column(name = "units", nullable = false)
    private int units;

    public static final String _face = "face";
    @Enumerated(EnumType.STRING)
    @Column(name = "face", nullable = false)
    private Face face;

    public static final String _mountedAt = "mountedAt";
    @Column(name = "mounted_at", nullable = false)
    private OffsetDateTime mountedAt;

    public static final String _removedAt = "removedAt";
    @Column(name = "removed_at")
    private OffsetDateTime removedAt;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getRackId() {
        return rackId;
    }

    public void setRackId(UUID rackId) {
        this.rackId = rackId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public int getUnitFrom() {
        return unitFrom;
    }

    public void setUnitFrom(int unitFrom) {
        this.unitFrom = unitFrom;
    }

    public int getUnits() {
        return units;
    }

    public void setUnits(int units) {
        this.units = units;
    }

    public Face getFace() {
        return face;
    }

    public void setFace(Face face) {
        this.face = face;
    }

    public OffsetDateTime getMountedAt() {
        return mountedAt;
    }

    public void setMountedAt(OffsetDateTime mountedAt) {
        this.mountedAt = mountedAt;
    }

    public OffsetDateTime getRemovedAt() {
        return removedAt;
    }

    public void setRemovedAt(OffsetDateTime removedAt) {
        this.removedAt = removedAt;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<RackMount> query(EntityManager em) {
        return new QueryBuilder<>(em, RackMount.class);
    }
}
