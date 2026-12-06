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

/** An item handed over at a posting. */
@Entity
@Table(name = "rel_posting_item")
public class PostingItem extends OrganisationRecord {
    public static final String _postingId = "postingId";
    @Column(name = "posting_id", nullable = false)
    private UUID postingId;

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public UUID getPostingId() {
        return postingId;
    }

    public void setPostingId(UUID postingId) {
        this.postingId = postingId;
    }

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public static QueryBuilder<PostingItem> query(EntityManager em) {
        return new QueryBuilder<>(em, PostingItem.class);
    }
}
