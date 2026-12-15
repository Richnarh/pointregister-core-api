package com.pointregister.finance.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.util.UUID;

/** The organisation's finance settings (one row; defaults when there is none). */
@Entity
@Table(name = "finance_settings")
public class FinanceSettings extends OrganisationRecord {
    public enum Framework { IAS16, IPSAS17 }

    /** MID_MONTH: in service on or before the 15th counts the month; FULL_MONTH: the month of acquisition counts; DAILY: pro rata. */
    public enum Convention { MID_MONTH, FULL_MONTH, DAILY, FULL_YEAR }

    public static final String _framework = "framework";
    @Enumerated(EnumType.STRING)
    @Column(name = "framework", nullable = false)
    private Framework framework = Framework.IAS16;

    public static final String _fyStartMonth = "fyStartMonth";
    @Column(name = "fy_start_month", nullable = false)
    private int fyStartMonth = 1;

    public static final String _capThreshold = "capThreshold";
    @Column(name = "cap_threshold", nullable = false)
    private BigDecimal capThreshold = new BigDecimal("1000");

    public static final String _convention = "convention";
    @Enumerated(EnumType.STRING)
    @Column(name = "convention", nullable = false)
    private Convention convention = Convention.MID_MONTH;

    public static final String _currency = "currency";
    @Column(name = "currency", nullable = false)
    private String currency = "GHS";

    public static final String _fourEyes = "fourEyes";
    @Column(name = "four_eyes", nullable = false)
    private boolean fourEyes;

    public static final String _vehicleCostCap = "vehicleCostCap";
    @Column(name = "vehicle_cost_cap")
    private BigDecimal vehicleCostCap;

    public static final String _partYearApportion = "partYearApportion";
    @Column(name = "part_year_apportion", nullable = false)
    private boolean partYearApportion;

    public Framework getFramework() {
        return framework;
    }

    public void setFramework(Framework framework) {
        this.framework = framework;
    }

    public int getFyStartMonth() {
        return fyStartMonth;
    }

    public void setFyStartMonth(int fyStartMonth) {
        this.fyStartMonth = fyStartMonth;
    }

    public BigDecimal getCapThreshold() {
        return capThreshold;
    }

    public void setCapThreshold(BigDecimal capThreshold) {
        this.capThreshold = capThreshold;
    }

    public Convention getConvention() {
        return convention;
    }

    public void setConvention(Convention convention) {
        this.convention = convention;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public boolean isFourEyes() {
        return fourEyes;
    }

    public void setFourEyes(boolean fourEyes) {
        this.fourEyes = fourEyes;
    }

    public BigDecimal getVehicleCostCap() {
        return vehicleCostCap;
    }

    public void setVehicleCostCap(BigDecimal vehicleCostCap) {
        this.vehicleCostCap = vehicleCostCap;
    }

    public boolean isPartYearApportion() {
        return partYearApportion;
    }

    public void setPartYearApportion(boolean partYearApportion) {
        this.partYearApportion = partYearApportion;
    }

    public static QueryBuilder<FinanceSettings> query(EntityManager em) {
        return new QueryBuilder<>(em, FinanceSettings.class);
    }
}
