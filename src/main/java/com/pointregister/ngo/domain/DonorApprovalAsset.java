package com.pointregister.ngo.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.util.UUID;

/** An asset a donor approval covers. */
@Entity
@Table(name = "donor_approval_asset")
public class DonorApprovalAsset extends OrganisationRecord {
    public static final String _approvalId = "approvalId";
    @Column(name = "approval_id", nullable = false)
    private UUID approvalId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public UUID getApprovalId() {
        return approvalId;
    }

    public void setApprovalId(UUID approvalId) {
        this.approvalId = approvalId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public static QueryBuilder<DonorApprovalAsset> query(EntityManager em) {
        return new QueryBuilder<>(em, DonorApprovalAsset.class);
    }
}
