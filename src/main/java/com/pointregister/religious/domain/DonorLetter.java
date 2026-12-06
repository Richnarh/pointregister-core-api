package com.pointregister.religious.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** A letter of appreciation to a donor for the items they gave. */
@Entity
@Table(name = "rel_letter")
public class DonorLetter extends OrganisationRecord {
    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _donor = "donor";
    @Column(name = "donor", nullable = false)
    private String donor;

    public static final String _assetIds = "assetIds";
    @JdbcTypeCode(SqlTypes.ARRAY)
    @Column(name = "asset_ids", nullable = false, columnDefinition = "uuid[]")
    private List<UUID> assetIds = new ArrayList<>();

    public static final String _issuedOn = "issuedOn";
    @Column(name = "issued_on", nullable = false)
    private LocalDate issuedOn;

    public static final String _signedBy = "signedBy";
    @Column(name = "signed_by")
    private String signedBy;

    public static final String _message = "message";
    @Column(name = "message")
    private String message;

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public String getDonor() {
        return donor;
    }

    public void setDonor(String donor) {
        this.donor = donor;
    }

    public List<UUID> getAssetIds() {
        return assetIds;
    }

    public void setAssetIds(List<UUID> assetIds) {
        this.assetIds = assetIds;
    }

    public LocalDate getIssuedOn() {
        return issuedOn;
    }

    public void setIssuedOn(LocalDate issuedOn) {
        this.issuedOn = issuedOn;
    }

    public String getSignedBy() {
        return signedBy;
    }

    public void setSignedBy(String signedBy) {
        this.signedBy = signedBy;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public static QueryBuilder<DonorLetter> query(EntityManager em) {
        return new QueryBuilder<>(em, DonorLetter.class);
    }
}
