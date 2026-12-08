package com.pointregister.construction.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.LocalDate;
import java.util.UUID;

/** A statutory examination or inspection of an asset: result, examiner, certificate and the next due. */
@Entity
@Table(name = "con_statutory")
public class StatutoryInspection extends OrganisationRecord {
    public enum Kind { THOROUGH_EXAMINATION, SCAFFOLD_INSPECTION, PRESSURE_TEST, ELECTRICAL_TEST, OTHER }
    public enum Result { PASS, PASS_WITH_DEFECTS, FAIL }

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _kind = "kind";
    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false)
    private Kind kind;

    public static final String _inspectedOn = "inspectedOn";
    @Column(name = "inspected_on", nullable = false)
    private LocalDate inspectedOn;

    public static final String _nextDueOn = "nextDueOn";
    @Column(name = "next_due_on", nullable = false)
    private LocalDate nextDueOn;

    public static final String _result = "result";
    @Enumerated(EnumType.STRING)
    @Column(name = "result", nullable = false)
    private Result result;

    public static final String _inspectorName = "inspectorName";
    @Column(name = "inspector_name", nullable = false)
    private String inspectorName;

    public static final String _inspectionBody = "inspectionBody";
    @Column(name = "inspection_body")
    private String inspectionBody;

    public static final String _certificateNumber = "certificateNumber";
    @Column(name = "certificate_number")
    private String certificateNumber;

    public static final String _defects = "defects";
    @Column(name = "defects")
    private String defects;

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

    public LocalDate getInspectedOn() {
        return inspectedOn;
    }

    public void setInspectedOn(LocalDate inspectedOn) {
        this.inspectedOn = inspectedOn;
    }

    public LocalDate getNextDueOn() {
        return nextDueOn;
    }

    public void setNextDueOn(LocalDate nextDueOn) {
        this.nextDueOn = nextDueOn;
    }

    public Result getResult() {
        return result;
    }

    public void setResult(Result result) {
        this.result = result;
    }

    public String getInspectorName() {
        return inspectorName;
    }

    public void setInspectorName(String inspectorName) {
        this.inspectorName = inspectorName;
    }

    public String getInspectionBody() {
        return inspectionBody;
    }

    public void setInspectionBody(String inspectionBody) {
        this.inspectionBody = inspectionBody;
    }

    public String getCertificateNumber() {
        return certificateNumber;
    }

    public void setCertificateNumber(String certificateNumber) {
        this.certificateNumber = certificateNumber;
    }

    public String getDefects() {
        return defects;
    }

    public void setDefects(String defects) {
        this.defects = defects;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<StatutoryInspection> query(EntityManager em) {
        return new QueryBuilder<>(em, StatutoryInspection.class);
    }
}
