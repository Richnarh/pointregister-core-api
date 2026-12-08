package com.pointregister.energy.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** A certificate an asset holds (licence, permit, test, calibration, fire, insurance): its number, issuer, dates, and what replaced it. */
@Entity
@Table(name = "compliance_certificate")
public class ComplianceCertificate extends OrganisationRecord {
    public enum Kind { NPA_LICENCE, EPA_PERMIT, PRESSURE_TEST, CALIBRATION, FIRE_CERTIFICATE, INSURANCE, OTHER }

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _kind = "kind";
    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false)
    private Kind kind;

    public static final String _title = "title";
    @Column(name = "title")
    private String title;

    public static final String _number = "number";
    @Column(name = "number")
    private String number;

    public static final String _issuer = "issuer";
    @Column(name = "issuer")
    private String issuer;

    public static final String _issuedOn = "issuedOn";
    @Column(name = "issued_on")
    private LocalDate issuedOn;

    public static final String _expiresOn = "expiresOn";
    @Column(name = "expires_on")
    private LocalDate expiresOn;

    public static final String _replacedById = "replacedById";
    @Column(name = "replaced_by_id")
    private UUID replacedById;

    public static final String _replacedAt = "replacedAt";
    @Column(name = "replaced_at")
    private OffsetDateTime replacedAt;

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

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public String getIssuer() {
        return issuer;
    }

    public void setIssuer(String issuer) {
        this.issuer = issuer;
    }

    public LocalDate getIssuedOn() {
        return issuedOn;
    }

    public void setIssuedOn(LocalDate issuedOn) {
        this.issuedOn = issuedOn;
    }

    public LocalDate getExpiresOn() {
        return expiresOn;
    }

    public void setExpiresOn(LocalDate expiresOn) {
        this.expiresOn = expiresOn;
    }

    public UUID getReplacedById() {
        return replacedById;
    }

    public void setReplacedById(UUID replacedById) {
        this.replacedById = replacedById;
    }

    public OffsetDateTime getReplacedAt() {
        return replacedAt;
    }

    public void setReplacedAt(OffsetDateTime replacedAt) {
        this.replacedAt = replacedAt;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<ComplianceCertificate> query(EntityManager em) {
        return new QueryBuilder<>(em, ComplianceCertificate.class);
    }
}
