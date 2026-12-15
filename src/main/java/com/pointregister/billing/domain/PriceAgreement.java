package com.pointregister.billing.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;

/**
 * A negotiated price for the organisation, used instead of the price list for its lines on the tier and interval
 * (one sector, or every sector when {@code sectorCode} is null) from {@code startsOn} to {@code endsOn} (null: open).
 * The multi-sector discount and a coupon apply on top only when {@code allowDiscounts}.
 */
@Entity
@Table(name = "price_agreement")
public class PriceAgreement extends OrganisationRecord {
    public static final String _sectorCode = "sectorCode";
    @Column(name = "sector_code")
    private String sectorCode;

    public static final String _tierCode = "tierCode";
    @Column(name = "tier_code", nullable = false)
    private String tierCode;

    public static final String _billingInterval = "billingInterval";
    @Enumerated(EnumType.STRING)
    @Column(name = "billing_interval", nullable = false)
    private Subscription.Interval billingInterval;

    public static final String _amount = "amount";
    @Column(name = "amount", nullable = false)
    private BigDecimal amount;

    public static final String _currency = "currency";
    @Column(name = "currency", nullable = false)
    private String currency;

    public static final String _startsOn = "startsOn";
    @Column(name = "starts_on", nullable = false)
    private LocalDate startsOn;

    public static final String _endsOn = "endsOn";
    @Column(name = "ends_on")
    private LocalDate endsOn;

    public static final String _allowDiscounts = "allowDiscounts";
    @Column(name = "allow_discounts", nullable = false)
    private boolean allowDiscounts;

    public static final String _reference = "reference";
    @Column(name = "reference")
    private String reference;

    public static final String _note = "note";
    @Column(name = "note")
    private String note;

    public static final String _endedEarlyAt = "endedEarlyAt";
    @Column(name = "ended_early_at")
    private OffsetDateTime endedEarlyAt;

    public String getSectorCode() {
        return sectorCode;
    }

    public void setSectorCode(String sectorCode) {
        this.sectorCode = sectorCode;
    }

    public String getTierCode() {
        return tierCode;
    }

    public void setTierCode(String tierCode) {
        this.tierCode = tierCode;
    }

    public Subscription.Interval getBillingInterval() {
        return billingInterval;
    }

    public void setBillingInterval(Subscription.Interval billingInterval) {
        this.billingInterval = billingInterval;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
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

    public boolean isAllowDiscounts() {
        return allowDiscounts;
    }

    public void setAllowDiscounts(boolean allowDiscounts) {
        this.allowDiscounts = allowDiscounts;
    }

    public String getReference() {
        return reference;
    }

    public void setReference(String reference) {
        this.reference = reference;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public OffsetDateTime getEndedEarlyAt() {
        return endedEarlyAt;
    }

    public void setEndedEarlyAt(OffsetDateTime endedEarlyAt) {
        this.endedEarlyAt = endedEarlyAt;
    }

    public static QueryBuilder<PriceAgreement> query(EntityManager em) {
        return new QueryBuilder<>(em, PriceAgreement.class);
    }
}
