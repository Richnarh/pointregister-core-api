package com.pointregister.finance.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** An asset's record in one book: what it cost, how it is depreciated, where it stands. */
@Entity
@Table(name = "asset_book")
public class AssetBook extends OrganisationRecord {
    /** POOL: the tax book's assets, written down in their class pool, not one by one. */
    public enum Method { STRAIGHT_LINE, REDUCING_BALANCE, UNITS_OF_PRODUCTION, NONE, POOL }

    public enum Measurement { COST, REVALUATION }

    /** NONE: no capital allowance (land). */
    public enum GraClass { CLASS_1, CLASS_2, CLASS_3, CLASS_4, CLASS_5, MINING, PETROLEUM, NONE }

    /** INCOMPLETE: the cost or the date in service is missing, so it is not depreciated. */
    public enum Status { ACTIVE, INCOMPLETE, FULLY_DEPRECIATED, DISPOSED }

    public static final String _assetId = "assetId";
    @Column(name = "asset_id", nullable = false)
    private UUID assetId;

    public static final String _bookId = "bookId";
    @Column(name = "book_id", nullable = false)
    private UUID bookId;

    public static final String _capitalised = "capitalised";
    @Column(name = "capitalised", nullable = false)
    private boolean capitalised = true;

    public static final String _cost = "cost";
    @Column(name = "cost", nullable = false)
    private BigDecimal cost = BigDecimal.ZERO;

    public static final String _inServiceDate = "inServiceDate";
    @Column(name = "in_service_date")
    private LocalDate inServiceDate;

    public static final String _method = "method";
    @Enumerated(EnumType.STRING)
    @Column(name = "method", nullable = false)
    private Method method = Method.STRAIGHT_LINE;

    public static final String _annualRate = "annualRate";
    @Column(name = "annual_rate")
    private BigDecimal annualRate;

    public static final String _lifeMonths = "lifeMonths";
    @Column(name = "life_months")
    private Integer lifeMonths;

    public static final String _residual = "residual";
    @Column(name = "residual", nullable = false)
    private BigDecimal residual = BigDecimal.ZERO;

    public static final String _meterFieldKey = "meterFieldKey";
    @Column(name = "meter_field_key")
    private String meterFieldKey;

    public static final String _totalUnits = "totalUnits";
    @Column(name = "total_units")
    private BigDecimal totalUnits;

    public static final String _unitsUsed = "unitsUsed";
    @Column(name = "units_used", nullable = false)
    private BigDecimal unitsUsed = BigDecimal.ZERO;

    public static final String _unitsBase = "unitsBase";
    @Column(name = "units_base")
    private BigDecimal unitsBase;

    public static final String _accumulated = "accumulated";
    @Column(name = "accumulated", nullable = false)
    private BigDecimal accumulated = BigDecimal.ZERO;

    public static final String _impairment = "impairment";
    @Column(name = "impairment", nullable = false)
    private BigDecimal impairment = BigDecimal.ZERO;

    public static final String _nbv = "nbv";
    @Column(name = "nbv", nullable = false)
    private BigDecimal nbv = BigDecimal.ZERO;

    public static final String _monthsCharged = "monthsCharged";
    @Column(name = "months_charged", nullable = false)
    private int monthsCharged;

    public static final String _depreciatedTo = "depreciatedTo";
    @Column(name = "depreciated_to")
    private LocalDate depreciatedTo;

    public static final String _measurement = "measurement";
    @Enumerated(EnumType.STRING)
    @Column(name = "measurement", nullable = false)
    private Measurement measurement = Measurement.COST;

    public static final String _revaluationSurplus = "revaluationSurplus";
    @Column(name = "revaluation_surplus", nullable = false)
    private BigDecimal revaluationSurplus = BigDecimal.ZERO;

    public static final String _revaluationExpensed = "revaluationExpensed";
    @Column(name = "revaluation_expensed", nullable = false)
    private BigDecimal revaluationExpensed = BigDecimal.ZERO;

    public static final String _graClass = "graClass";
    @Enumerated(EnumType.STRING)
    @Column(name = "gra_class")
    private GraClass graClass;

    public static final String _poolId = "poolId";
    @Column(name = "pool_id")
    private UUID poolId;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status = Status.ACTIVE;

    public static final String _disposedOn = "disposedOn";
    @Column(name = "disposed_on")
    private LocalDate disposedOn;

    public static final String _overridden = "overridden";
    @Column(name = "overridden", nullable = false)
    private boolean overridden;

    public static final String _shadowNbv = "shadowNbv";
    @Column(name = "shadow_nbv")
    private BigDecimal shadowNbv;

    public UUID getAssetId() {
        return assetId;
    }

    public void setAssetId(UUID assetId) {
        this.assetId = assetId;
    }

    public UUID getBookId() {
        return bookId;
    }

    public void setBookId(UUID bookId) {
        this.bookId = bookId;
    }

    public boolean isCapitalised() {
        return capitalised;
    }

    public void setCapitalised(boolean capitalised) {
        this.capitalised = capitalised;
    }

    public BigDecimal getCost() {
        return cost;
    }

    public void setCost(BigDecimal cost) {
        this.cost = cost;
    }

    public LocalDate getInServiceDate() {
        return inServiceDate;
    }

    public void setInServiceDate(LocalDate inServiceDate) {
        this.inServiceDate = inServiceDate;
    }

    public Method getMethod() {
        return method;
    }

    public void setMethod(Method method) {
        this.method = method;
    }

    public BigDecimal getAnnualRate() {
        return annualRate;
    }

    public void setAnnualRate(BigDecimal annualRate) {
        this.annualRate = annualRate;
    }

    public Integer getLifeMonths() {
        return lifeMonths;
    }

    public void setLifeMonths(Integer lifeMonths) {
        this.lifeMonths = lifeMonths;
    }

    public BigDecimal getResidual() {
        return residual;
    }

    public void setResidual(BigDecimal residual) {
        this.residual = residual;
    }

    public String getMeterFieldKey() {
        return meterFieldKey;
    }

    public void setMeterFieldKey(String meterFieldKey) {
        this.meterFieldKey = meterFieldKey;
    }

    public BigDecimal getTotalUnits() {
        return totalUnits;
    }

    public void setTotalUnits(BigDecimal totalUnits) {
        this.totalUnits = totalUnits;
    }

    public BigDecimal getUnitsUsed() {
        return unitsUsed;
    }

    public void setUnitsUsed(BigDecimal unitsUsed) {
        this.unitsUsed = unitsUsed;
    }

    public BigDecimal getUnitsBase() {
        return unitsBase;
    }

    public void setUnitsBase(BigDecimal unitsBase) {
        this.unitsBase = unitsBase;
    }

    public BigDecimal getAccumulated() {
        return accumulated;
    }

    public void setAccumulated(BigDecimal accumulated) {
        this.accumulated = accumulated;
    }

    public BigDecimal getImpairment() {
        return impairment;
    }

    public void setImpairment(BigDecimal impairment) {
        this.impairment = impairment;
    }

    public BigDecimal getNbv() {
        return nbv;
    }

    public void setNbv(BigDecimal nbv) {
        this.nbv = nbv;
    }

    public int getMonthsCharged() {
        return monthsCharged;
    }

    public void setMonthsCharged(int monthsCharged) {
        this.monthsCharged = monthsCharged;
    }

    public LocalDate getDepreciatedTo() {
        return depreciatedTo;
    }

    public void setDepreciatedTo(LocalDate depreciatedTo) {
        this.depreciatedTo = depreciatedTo;
    }

    public Measurement getMeasurement() {
        return measurement;
    }

    public void setMeasurement(Measurement measurement) {
        this.measurement = measurement;
    }

    public BigDecimal getRevaluationSurplus() {
        return revaluationSurplus;
    }

    public void setRevaluationSurplus(BigDecimal revaluationSurplus) {
        this.revaluationSurplus = revaluationSurplus;
    }

    public BigDecimal getRevaluationExpensed() {
        return revaluationExpensed;
    }

    public void setRevaluationExpensed(BigDecimal revaluationExpensed) {
        this.revaluationExpensed = revaluationExpensed;
    }

    public GraClass getGraClass() {
        return graClass;
    }

    public void setGraClass(GraClass graClass) {
        this.graClass = graClass;
    }

    public UUID getPoolId() {
        return poolId;
    }

    public void setPoolId(UUID poolId) {
        this.poolId = poolId;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public LocalDate getDisposedOn() {
        return disposedOn;
    }

    public void setDisposedOn(LocalDate disposedOn) {
        this.disposedOn = disposedOn;
    }

    public boolean isOverridden() {
        return overridden;
    }

    public void setOverridden(boolean overridden) {
        this.overridden = overridden;
    }

    public BigDecimal getShadowNbv() {
        return shadowNbv;
    }

    public void setShadowNbv(BigDecimal shadowNbv) {
        this.shadowNbv = shadowNbv;
    }

    public static QueryBuilder<AssetBook> query(EntityManager em) {
        return new QueryBuilder<>(em, AssetBook.class);
    }

    public static final String _businessUsePercent = "businessUsePercent";
    @Column(name = "business_use_percent")
    private java.math.BigDecimal businessUsePercent = java.math.BigDecimal.valueOf(100);

    public static final String _nonCommercialVehicle = "nonCommercialVehicle";
    @Column(name = "non_commercial_vehicle")
    private boolean nonCommercialVehicle;

    public java.math.BigDecimal getBusinessUsePercent() {
        return businessUsePercent;
    }

    public void setBusinessUsePercent(java.math.BigDecimal businessUsePercent) {
        this.businessUsePercent = businessUsePercent;
    }

    public boolean isNonCommercialVehicle() {
        return nonCommercialVehicle;
    }

    public void setNonCommercialVehicle(boolean nonCommercialVehicle) {
        this.nonCommercialVehicle = nonCommercialVehicle;
    }
}
