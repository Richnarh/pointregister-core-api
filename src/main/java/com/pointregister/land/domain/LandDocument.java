package com.pointregister.land.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** A parcel's document with its file. */
@Entity
@Table(name = "land_document")
public class LandDocument extends OrganisationRecord {
    public enum DocType { INDENTURE, LAND_TITLE, SITE_PLAN, SEARCH_REPORT, COURT_ORDER, LEASE_AGREEMENT, GROUND_RENT_RECEIPT, RATES_RECEIPT, VALUATION, SURVEY, OTHER }

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _docType = "docType";
    @Enumerated(EnumType.STRING)
    @Column(name = "doc_type", nullable = false)
    private DocType docType;

    public static final String _title = "title";
    @Column(name = "title", nullable = false)
    private String title;

    public static final String _reference = "reference";
    @Column(name = "reference")
    private String reference;

    public static final String _issuedOn = "issuedOn";
    @Column(name = "issued_on")
    private LocalDate issuedOn;

    public static final String _expiresOn = "expiresOn";
    @Column(name = "expires_on")
    private LocalDate expiresOn;

    public static final String _mediaId = "mediaId";
    @Column(name = "media_id", nullable = false)
    private UUID mediaId;

    public static final String _notes = "notes";
    @Column(name = "notes")
    private String notes;

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public DocType getDocType() {
        return docType;
    }

    public void setDocType(DocType docType) {
        this.docType = docType;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getReference() {
        return reference;
    }

    public void setReference(String reference) {
        this.reference = reference;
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

    public UUID getMediaId() {
        return mediaId;
    }

    public void setMediaId(UUID mediaId) {
        this.mediaId = mediaId;
    }

    public String getNotes() {
        return notes;
    }

    public void setNotes(String notes) {
        this.notes = notes;
    }

    public static QueryBuilder<LandDocument> query(EntityManager em) {
        return new QueryBuilder<>(em, LandDocument.class);
    }
}
