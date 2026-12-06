package com.pointregister.publicsector.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** One asset's embossed number checked on a day: what was seen and whether it matches the register. */
@Entity
@Table(name = "ps_embossing_check")
public class EmbossingCheck extends OrganisationRecord {
    public enum Result { MATCH, MISMATCH, ILLEGIBLE, MISSING }

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _checkedOn = "checkedOn";
    @Column(name = "checked_on", nullable = false)
    private LocalDate checkedOn;

    public static final String _numberSeen = "numberSeen";
    @Column(name = "number_seen")
    private String numberSeen;

    public static final String _result = "result";
    @Enumerated(EnumType.STRING)
    @Column(name = "result", nullable = false)
    private Result result;

    public static final String _checkedBy = "checkedBy";
    @Column(name = "checked_by")
    private String checkedBy;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public LocalDate getCheckedOn() {
        return checkedOn;
    }

    public void setCheckedOn(LocalDate checkedOn) {
        this.checkedOn = checkedOn;
    }

    public String getNumberSeen() {
        return numberSeen;
    }

    public void setNumberSeen(String numberSeen) {
        this.numberSeen = numberSeen;
    }

    public Result getResult() {
        return result;
    }

    public void setResult(Result result) {
        this.result = result;
    }

    public String getCheckedBy() {
        return checkedBy;
    }

    public void setCheckedBy(String checkedBy) {
        this.checkedBy = checkedBy;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<EmbossingCheck> query(EntityManager em) {
        return new QueryBuilder<>(em, EmbossingCheck.class);
    }
}
