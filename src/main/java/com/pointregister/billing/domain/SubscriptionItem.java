package com.pointregister.billing.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** A sector's line on the subscription: its tier and where it stands. */
@Entity
@Table(name = "subscription_item")
public class SubscriptionItem extends OrganisationRecord {
    public enum Status { TRIAL, ACTIVE, GRACE, READ_ONLY, CANCELLED }

    public static final String _subscriptionId = "subscriptionId";
    @Column(name = "subscription_id", nullable = false)
    private UUID subscriptionId;

    public static final String _sectorCode = "sectorCode";
    @Column(name = "sector_code", nullable = false)
    private String sectorCode;

    public static final String _tierCode = "tierCode";
    @Column(name = "tier_code", nullable = false)
    private String tierCode;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _trialEndsAt = "trialEndsAt";
    @Column(name = "trial_ends_at")
    private OffsetDateTime trialEndsAt;

    public static final String _billedFrom = "billedFrom";
    @Column(name = "billed_from")
    private LocalDate billedFrom;

    public static final String _nextTierCode = "nextTierCode";
    @Column(name = "next_tier_code")
    private String nextTierCode;

    public static final String _cancelAtPeriodEnd = "cancelAtPeriodEnd";
    @Column(name = "cancel_at_period_end", nullable = false)
    private boolean cancelAtPeriodEnd;

    public static final String _graceEndsOn = "graceEndsOn";
    @Column(name = "grace_ends_on")
    private LocalDate graceEndsOn;

    public static final String _cancelledOn = "cancelledOn";
    @Column(name = "cancelled_on")
    private LocalDate cancelledOn;

    public UUID getSubscriptionId() {
        return subscriptionId;
    }

    public void setSubscriptionId(UUID subscriptionId) {
        this.subscriptionId = subscriptionId;
    }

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

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public OffsetDateTime getTrialEndsAt() {
        return trialEndsAt;
    }

    public void setTrialEndsAt(OffsetDateTime trialEndsAt) {
        this.trialEndsAt = trialEndsAt;
    }

    public LocalDate getBilledFrom() {
        return billedFrom;
    }

    public void setBilledFrom(LocalDate billedFrom) {
        this.billedFrom = billedFrom;
    }

    public String getNextTierCode() {
        return nextTierCode;
    }

    public void setNextTierCode(String nextTierCode) {
        this.nextTierCode = nextTierCode;
    }

    public boolean isCancelAtPeriodEnd() {
        return cancelAtPeriodEnd;
    }

    public void setCancelAtPeriodEnd(boolean cancelAtPeriodEnd) {
        this.cancelAtPeriodEnd = cancelAtPeriodEnd;
    }

    public LocalDate getGraceEndsOn() {
        return graceEndsOn;
    }

    public void setGraceEndsOn(LocalDate graceEndsOn) {
        this.graceEndsOn = graceEndsOn;
    }

    public LocalDate getCancelledOn() {
        return cancelledOn;
    }

    public void setCancelledOn(LocalDate cancelledOn) {
        this.cancelledOn = cancelledOn;
    }

    public static QueryBuilder<SubscriptionItem> query(EntityManager em) {
        return new QueryBuilder<>(em, SubscriptionItem.class);
    }
}
