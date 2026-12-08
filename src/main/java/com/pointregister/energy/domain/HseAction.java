package com.pointregister.energy.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** A corrective action: what must be put right, by whom and when, often from a failed inspection item. */
@Entity
@Table(name = "hse_action")
public class HseAction extends OrganisationRecord {
    public enum Severity { LOW, MEDIUM, HIGH, CRITICAL }
    public enum Status { OPEN, DONE, CANCELLED }

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _branchId = "branchId";
    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id")
    private UUID assetId;

    public static final String _locationId = "locationId";
    @Column(name = "location_id")
    private UUID locationId;

    public static final String _inspectionId = "inspectionId";
    @Column(name = "inspection_id")
    private UUID inspectionId;

    public static final String _itemKey = "itemKey";
    @Column(name = "item_key")
    private String itemKey;

    public static final String _title = "title";
    @Column(name = "title", nullable = false)
    private String title;

    public static final String _severity = "severity";
    @Enumerated(EnumType.STRING)
    @Column(name = "severity", nullable = false)
    private Severity severity;

    public static final String _ownerMembershipId = "ownerMembershipId";
    @Column(name = "owner_membership_id")
    private UUID ownerMembershipId;

    public static final String _ownerName = "ownerName";
    @Column(name = "owner_name")
    private String ownerName;

    public static final String _dueOn = "dueOn";
    @Column(name = "due_on")
    private LocalDate dueOn;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _closedAt = "closedAt";
    @Column(name = "closed_at")
    private OffsetDateTime closedAt;

    public static final String _closedNote = "closedNote";
    @Column(name = "closed_note")
    private String closedNote;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public UUID getBranchId() {
        return branchId;
    }

    public void setBranchId(UUID branchId) {
        this.branchId = branchId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public UUID getLocationId() {
        return locationId;
    }

    public void setLocationId(UUID locationId) {
        this.locationId = locationId;
    }

    public UUID getInspectionId() {
        return inspectionId;
    }

    public void setInspectionId(UUID inspectionId) {
        this.inspectionId = inspectionId;
    }

    public String getItemKey() {
        return itemKey;
    }

    public void setItemKey(String itemKey) {
        this.itemKey = itemKey;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public Severity getSeverity() {
        return severity;
    }

    public void setSeverity(Severity severity) {
        this.severity = severity;
    }

    public UUID getOwnerMembershipId() {
        return ownerMembershipId;
    }

    public void setOwnerMembershipId(UUID ownerMembershipId) {
        this.ownerMembershipId = ownerMembershipId;
    }

    public String getOwnerName() {
        return ownerName;
    }

    public void setOwnerName(String ownerName) {
        this.ownerName = ownerName;
    }

    public LocalDate getDueOn() {
        return dueOn;
    }

    public void setDueOn(LocalDate dueOn) {
        this.dueOn = dueOn;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public OffsetDateTime getClosedAt() {
        return closedAt;
    }

    public void setClosedAt(OffsetDateTime closedAt) {
        this.closedAt = closedAt;
    }

    public String getClosedNote() {
        return closedNote;
    }

    public void setClosedNote(String closedNote) {
        this.closedNote = closedNote;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<HseAction> query(EntityManager em) {
        return new QueryBuilder<>(em, HseAction.class);
    }
}
