package com.pointregister.business.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.util.UUID;

/** An asset an insurance policy covers, with its own sum insured. */
@Entity
@Table(name = "biz_policy_asset")
public class PolicyAsset extends OrganisationRecord {

    public static final String _policyId = "policyId";
    @Column(name = "policy_id", nullable = false)
    private UUID policyId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _sumInsured = "sumInsured";
    @Column(name = "sum_insured")
    private BigDecimal sumInsured;

    public UUID getPolicyId() {
        return policyId;
    }

    public void setPolicyId(UUID policyId) {
        this.policyId = policyId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public BigDecimal getSumInsured() {
        return sumInsured;
    }

    public void setSumInsured(BigDecimal sumInsured) {
        this.sumInsured = sumInsured;
    }

    public static QueryBuilder<PolicyAsset> query(EntityManager em) {
        return new QueryBuilder<>(em, PolicyAsset.class);
    }
}
