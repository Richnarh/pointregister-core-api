package com.pointregister.business.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/** An insurance policy: insurer, number, kind, period, sum insured, premium and excess. */
@Entity
@Table(name = "biz_policy")
public class InsurancePolicy extends OrganisationRecord {
    public enum Kind { ALL_RISKS, FIRE_AND_PERILS, BURGLARY, MOTOR, ELECTRONIC_EQUIPMENT, MACHINERY_BREAKDOWN, GOODS_IN_TRANSIT, OTHER }

    public static final String _policyNumber = "policyNumber";
    @Column(name = "policy_number", nullable = false)
    private String policyNumber;

    public static final String _insurer = "insurer";
    @Column(name = "insurer", nullable = false)
    private String insurer;

    public static final String _broker = "broker";
    @Column(name = "broker")
    private String broker;

    public static final String _kind = "kind";
    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false)
    private Kind kind;

    public static final String _startsOn = "startsOn";
    @Column(name = "starts_on", nullable = false)
    private LocalDate startsOn;

    public static final String _endsOn = "endsOn";
    @Column(name = "ends_on", nullable = false)
    private LocalDate endsOn;

    public static final String _sumInsured = "sumInsured";
    @Column(name = "sum_insured")
    private BigDecimal sumInsured;

    public static final String _premium = "premium";
    @Column(name = "premium")
    private BigDecimal premium;

    public static final String _excess = "excess";
    @Column(name = "excess")
    private BigDecimal excess;

    public static final String _currency = "currency";
    @Column(name = "currency", nullable = false)
    private String currency;

    public static final String _cancelledOn = "cancelledOn";
    @Column(name = "cancelled_on")
    private LocalDate cancelledOn;

    public static final String _cancelReason = "cancelReason";
    @Column(name = "cancel_reason")
    private String cancelReason;

    public static final String _renewedFromId = "renewedFromId";
    @Column(name = "renewed_from_id")
    private UUID renewedFromId;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public String getPolicyNumber() {
        return policyNumber;
    }

    public void setPolicyNumber(String policyNumber) {
        this.policyNumber = policyNumber;
    }

    public String getInsurer() {
        return insurer;
    }

    public void setInsurer(String insurer) {
        this.insurer = insurer;
    }

    public String getBroker() {
        return broker;
    }

    public void setBroker(String broker) {
        this.broker = broker;
    }

    public Kind getKind() {
        return kind;
    }

    public void setKind(Kind kind) {
        this.kind = kind;
    }

    public LocalDate getStartsOn() {
        return startsOn;
    }

    public void setStartsOn(LocalDate startsOn) {
        this.startsOn = startsOn;
    }

    public LocalDate getEndsOn() {
        return endsOn;
    }

    public void setEndsOn(LocalDate endsOn) {
        this.endsOn = endsOn;
    }

    public BigDecimal getSumInsured() {
        return sumInsured;
    }

    public void setSumInsured(BigDecimal sumInsured) {
        this.sumInsured = sumInsured;
    }

    public BigDecimal getPremium() {
        return premium;
    }

    public void setPremium(BigDecimal premium) {
        this.premium = premium;
    }

    public BigDecimal getExcess() {
        return excess;
    }

    public void setExcess(BigDecimal excess) {
        this.excess = excess;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public LocalDate getCancelledOn() {
        return cancelledOn;
    }

    public void setCancelledOn(LocalDate cancelledOn) {
        this.cancelledOn = cancelledOn;
    }

    public String getCancelReason() {
        return cancelReason;
    }

    public void setCancelReason(String cancelReason) {
        this.cancelReason = cancelReason;
    }

    public UUID getRenewedFromId() {
        return renewedFromId;
    }

    public void setRenewedFromId(UUID renewedFromId) {
        this.renewedFromId = renewedFromId;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public static QueryBuilder<InsurancePolicy> query(EntityManager em) {
        return new QueryBuilder<>(em, InsurancePolicy.class);
    }
}
