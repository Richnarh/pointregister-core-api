package com.pointregister.finance.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

/** A pool's capital allowance computation for one year of assessment. */
@Entity
@Table(name = "tax_pool_year")
public class TaxPoolYear extends OrganisationRecord {
    public enum Status { DRAFT, FINAL }

    public static final String _poolId = "poolId";
    @Column(name = "pool_id", nullable = false)
    private UUID poolId;

    public static final String _year = "year";
    @Column(name = "year", nullable = false)
    private int year;

    public static final String _openingWdv = "openingWdv";
    @Column(name = "opening_wdv", nullable = false)
    private BigDecimal openingWdv = BigDecimal.ZERO;

    public static final String _additions = "additions";
    @Column(name = "additions", nullable = false)
    private BigDecimal additions = BigDecimal.ZERO;

    public static final String _disposalProceeds = "disposalProceeds";
    @Column(name = "disposal_proceeds", nullable = false)
    private BigDecimal disposalProceeds = BigDecimal.ZERO;

    public static final String _allowance = "allowance";
    @Column(name = "allowance", nullable = false)
    private BigDecimal allowance = BigDecimal.ZERO;

    public static final String _balancingCharge = "balancingCharge";
    @Column(name = "balancing_charge", nullable = false)
    private BigDecimal balancingCharge = BigDecimal.ZERO;

    public static final String _closingWdv = "closingWdv";
    @Column(name = "closing_wdv", nullable = false)
    private BigDecimal closingWdv = BigDecimal.ZERO;

    public static final String _openingImported = "openingImported";
    @Column(name = "opening_imported", nullable = false)
    private boolean openingImported;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.DRAFT;

    public static final String _computedAt = "computedAt";
    @Column(name = "computed_at")
    private OffsetDateTime computedAt;

    public static final String _finalisedAt = "finalisedAt";
    @Column(name = "finalised_at")
    private OffsetDateTime finalisedAt;

    public static final String _finalisedByMembershipId = "finalisedByMembershipId";
    @Column(name = "finalised_by_membership_id")
    private UUID finalisedByMembershipId;

    public UUID getPoolId() {
        return poolId;
    }

    public void setPoolId(UUID poolId) {
        this.poolId = poolId;
    }

    public int getYear() {
        return year;
    }

    public void setYear(int year) {
        this.year = year;
    }

    public BigDecimal getOpeningWdv() {
        return openingWdv;
    }

    public void setOpeningWdv(BigDecimal openingWdv) {
        this.openingWdv = openingWdv;
    }

    public BigDecimal getAdditions() {
        return additions;
    }

    public void setAdditions(BigDecimal additions) {
        this.additions = additions;
    }

    public BigDecimal getDisposalProceeds() {
        return disposalProceeds;
    }

    public void setDisposalProceeds(BigDecimal disposalProceeds) {
        this.disposalProceeds = disposalProceeds;
    }

    public BigDecimal getAllowance() {
        return allowance;
    }

    public void setAllowance(BigDecimal allowance) {
        this.allowance = allowance;
    }

    public BigDecimal getBalancingCharge() {
        return balancingCharge;
    }

    public void setBalancingCharge(BigDecimal balancingCharge) {
        this.balancingCharge = balancingCharge;
    }

    public BigDecimal getClosingWdv() {
        return closingWdv;
    }

    public void setClosingWdv(BigDecimal closingWdv) {
        this.closingWdv = closingWdv;
    }

    public boolean isOpeningImported() {
        return openingImported;
    }

    public void setOpeningImported(boolean openingImported) {
        this.openingImported = openingImported;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public OffsetDateTime getComputedAt() {
        return computedAt;
    }

    public void setComputedAt(OffsetDateTime computedAt) {
        this.computedAt = computedAt;
    }

    public OffsetDateTime getFinalisedAt() {
        return finalisedAt;
    }

    public void setFinalisedAt(OffsetDateTime finalisedAt) {
        this.finalisedAt = finalisedAt;
    }

    public UUID getFinalisedByMembershipId() {
        return finalisedByMembershipId;
    }

    public void setFinalisedByMembershipId(UUID finalisedByMembershipId) {
        this.finalisedByMembershipId = finalisedByMembershipId;
    }

    public static QueryBuilder<TaxPoolYear> query(EntityManager em) {
        return new QueryBuilder<>(em, TaxPoolYear.class);
    }

    public static final String _basisDays = "basisDays";
    @Column(name = "basis_days")
    private Integer basisDays;

    public static final String _repairs = "repairs";
    @Column(name = "repairs")
    private java.math.BigDecimal repairs = java.math.BigDecimal.ZERO;

    public static final String _repairsAdded = "repairsAdded";
    @Column(name = "repairs_added")
    private java.math.BigDecimal repairsAdded = java.math.BigDecimal.ZERO;

    public static final String _allowanceNote = "allowanceNote";
    @Column(name = "allowance_note")
    private String allowanceNote;

    public Integer getBasisDays() {
        return basisDays;
    }

    public void setBasisDays(Integer basisDays) {
        this.basisDays = basisDays;
    }

    public java.math.BigDecimal getRepairs() {
        return repairs;
    }

    public void setRepairs(java.math.BigDecimal repairs) {
        this.repairs = repairs;
    }

    public java.math.BigDecimal getRepairsAdded() {
        return repairsAdded;
    }

    public void setRepairsAdded(java.math.BigDecimal repairsAdded) {
        this.repairsAdded = repairsAdded;
    }

    public String getAllowanceNote() {
        return allowanceNote;
    }

    public void setAllowanceNote(String allowanceNote) {
        this.allowanceNote = allowanceNote;
    }
}
