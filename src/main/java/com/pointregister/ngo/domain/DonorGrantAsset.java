package com.pointregister.ngo.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.util.UUID;

/** An asset bought with a grant's money: the donor's share and whether its leaving needs the donor's approval. */
@Entity
@Table(name = "donor_grant_asset")
public class DonorGrantAsset extends OrganisationRecord {
    public static final String _grantId = "grantId";
    @Column(name = "grant_id", nullable = false)
    private UUID grantId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _sharePercent = "sharePercent";
    @Column(name = "share_percent", nullable = false)
    private BigDecimal sharePercent;

    public static final String _fundedAmount = "fundedAmount";
    @Column(name = "funded_amount")
    private BigDecimal fundedAmount;

    public static final String _needsApproval = "needsApproval";
    @Column(name = "needs_approval", nullable = false)
    private boolean needsApproval;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public UUID getGrantId() {
        return grantId;
    }

    public void setGrantId(UUID grantId) {
        this.grantId = grantId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public BigDecimal getSharePercent() {
        return sharePercent;
    }

    public void setSharePercent(BigDecimal sharePercent) {
        this.sharePercent = sharePercent;
    }

    public BigDecimal getFundedAmount() {
        return fundedAmount;
    }

    public void setFundedAmount(BigDecimal fundedAmount) {
        this.fundedAmount = fundedAmount;
    }

    public boolean isNeedsApproval() {
        return needsApproval;
    }

    public void setNeedsApproval(boolean needsApproval) {
        this.needsApproval = needsApproval;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<DonorGrantAsset> query(EntityManager em) {
        return new QueryBuilder<>(em, DonorGrantAsset.class);
    }
}
