package com.pointregister.billing.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** A coupon the organisation used. */
@Entity
@Table(name = "coupon_redemption")
public class CouponRedemption extends OrganisationRecord {
    public static final String _couponId = "couponId";
    @Column(name = "coupon_id", nullable = false)
    private UUID couponId;

    public static final String _subscriptionId = "subscriptionId";
    @Column(name = "subscription_id", nullable = false)
    private UUID subscriptionId;

    public static final String _redeemedAt = "redeemedAt";
    @Column(name = "redeemed_at", nullable = false)
    private OffsetDateTime redeemedAt;

    public UUID getCouponId() {
        return couponId;
    }

    public void setCouponId(UUID couponId) {
        this.couponId = couponId;
    }

    public UUID getSubscriptionId() {
        return subscriptionId;
    }

    public void setSubscriptionId(UUID subscriptionId) {
        this.subscriptionId = subscriptionId;
    }

    public OffsetDateTime getRedeemedAt() {
        return redeemedAt;
    }

    public void setRedeemedAt(OffsetDateTime redeemedAt) {
        this.redeemedAt = redeemedAt;
    }

    public static QueryBuilder<CouponRedemption> query(EntityManager em) {
        return new QueryBuilder<>(em, CouponRedemption.class);
    }
}
