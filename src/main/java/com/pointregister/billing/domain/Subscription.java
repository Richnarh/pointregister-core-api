package com.pointregister.billing.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** One per organisation: the billing interval, cycle, payment method, coupon and billing details. */
@Entity
@Table(name = "subscription")
public class Subscription extends OrganisationRecord {
    public enum Interval { MONTHLY, YEARLY }
    public enum Method { PAYSTACK, BANK_TRANSFER }

    public static final String _billingInterval = "billingInterval";
    @Enumerated(EnumType.STRING)
    @Column(name = "billing_interval", nullable = false)
    private Interval billingInterval;

    public static final String _nextInterval = "nextInterval";
    @Enumerated(EnumType.STRING)
    @Column(name = "next_interval")
    private Interval nextInterval;

    public static final String _currency = "currency";
    @Column(name = "currency", nullable = false)
    private String currency;

    public static final String _periodStart = "periodStart";
    @Column(name = "period_start")
    private LocalDate periodStart;

    public static final String _periodEnd = "periodEnd";
    @Column(name = "period_end")
    private LocalDate periodEnd;

    public static final String _paymentMethod = "paymentMethod";
    @Enumerated(EnumType.STRING)
    @Column(name = "payment_method")
    private Method paymentMethod;

    public static final String _couponId = "couponId";
    @Column(name = "coupon_id")
    private UUID couponId;

    public static final String _couponCyclesLeft = "couponCyclesLeft";
    @Column(name = "coupon_cycles_left")
    private Integer couponCyclesLeft;

    public static final String _billingName = "billingName";
    @Column(name = "billing_name")
    private String billingName;

    public static final String _billingAddress = "billingAddress";
    @Column(name = "billing_address")
    private String billingAddress;

    public static final String _tin = "tin";
    @Column(name = "tin")
    private String tin;

    public static final String _billingEmail = "billingEmail";
    @Column(name = "billing_email")
    private String billingEmail;

    public static final String _creditBalance = "creditBalance";
    @Column(name = "credit_balance", nullable = false)
    private BigDecimal creditBalance;

    public Interval getBillingInterval() {
        return billingInterval;
    }

    public void setBillingInterval(Interval billingInterval) {
        this.billingInterval = billingInterval;
    }

    public Interval getNextInterval() {
        return nextInterval;
    }

    public void setNextInterval(Interval nextInterval) {
        this.nextInterval = nextInterval;
    }

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public LocalDate getPeriodStart() {
        return periodStart;
    }

    public void setPeriodStart(LocalDate periodStart) {
        this.periodStart = periodStart;
    }

    public LocalDate getPeriodEnd() {
        return periodEnd;
    }

    public void setPeriodEnd(LocalDate periodEnd) {
        this.periodEnd = periodEnd;
    }

    public Method getPaymentMethod() {
        return paymentMethod;
    }

    public void setPaymentMethod(Method paymentMethod) {
        this.paymentMethod = paymentMethod;
    }

    public UUID getCouponId() {
        return couponId;
    }

    public void setCouponId(UUID couponId) {
        this.couponId = couponId;
    }

    public Integer getCouponCyclesLeft() {
        return couponCyclesLeft;
    }

    public void setCouponCyclesLeft(Integer couponCyclesLeft) {
        this.couponCyclesLeft = couponCyclesLeft;
    }

    public String getBillingName() {
        return billingName;
    }

    public void setBillingName(String billingName) {
        this.billingName = billingName;
    }

    public String getBillingAddress() {
        return billingAddress;
    }

    public void setBillingAddress(String billingAddress) {
        this.billingAddress = billingAddress;
    }

    public String getTin() {
        return tin;
    }

    public void setTin(String tin) {
        this.tin = tin;
    }

    public String getBillingEmail() {
        return billingEmail;
    }

    public void setBillingEmail(String billingEmail) {
        this.billingEmail = billingEmail;
    }

    public BigDecimal getCreditBalance() {
        return creditBalance;
    }

    public void setCreditBalance(BigDecimal creditBalance) {
        this.creditBalance = creditBalance;
    }

    public static QueryBuilder<Subscription> query(EntityManager em) {
        return new QueryBuilder<>(em, Subscription.class);
    }
}
