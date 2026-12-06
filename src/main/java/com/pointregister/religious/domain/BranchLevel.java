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

/** A branch's level in the faith body's tree. */
@Entity
@Table(name = "rel_branch_level")
public class BranchLevel extends OrganisationRecord {
    public static final String _branchId = "branchId";
    @Column(name = "branch_id", nullable = false)
    private UUID branchId;

    public static final String _level = "level";
    @Column(name = "level", nullable = false)
    private String level;

    public UUID getBranchId() {
        return branchId;
    }

    public void setBranchId(UUID branchId) {
        this.branchId = branchId;
    }

    public String getLevel() {
        return level;
    }

    public void setLevel(String level) {
        this.level = level;
    }

    public static QueryBuilder<BranchLevel> query(EntityManager em) {
        return new QueryBuilder<>(em, BranchLevel.class);
    }
}
