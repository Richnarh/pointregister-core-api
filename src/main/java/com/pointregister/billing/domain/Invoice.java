package com.pointregister.billing.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;
import org.hibernate.annotations.ColumnTransformer;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** An invoice of the subscription: a renewal, a proration or one made by hand. */
@Entity
@Table(name = "invoice")
public class Invoice extends OrganisationRecord {
    public enum Kind { RENEWAL, PRORATION, MANUAL }
    public enum Status { DRAFT, OPEN, PAID, VOID, UNCOLLECTIBLE }

    public static final String _subscriptionId = "subscriptionId";
    @Column(name = "subscription_id", nullable = false)
    private UUID subscriptionId;

    public static final String _number = "number";
    @Column(name = "number", nullable = false)
    private String number;

    public static final String _kind = "kind";
    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false)
    private Kind kind;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _billingInterval = "billingInterval";
    @Enumerated(EnumType.STRING)
    @Column(name = "billing_interval", nullable = false)
    private Subscription.Interval billingInterval;

    public static final String _periodStart = "periodStart";
    @Column(name = "period_start", nullable = false)
    private LocalDate periodStart;

    public static final String _periodEnd = "periodEnd";
    @Column(name = "period_end", nullable = false)
    private LocalDate periodEnd;

    public static final String _currency = "currency";
    @Column(name = "currency", nullable = false)
    private String currency;

    public static final String _subtotal = "subtotal";
    @Column(name = "subtotal", nullable = false)
    private BigDecimal subtotal;

    public static final String _discountTotal = "discountTotal";
    @Column(name = "discount_total", nullable = false)
    private BigDecimal discountTotal;

    public static final String _couponTotal = "couponTotal";
    @Column(name = "coupon_total", nullable = false)
    private BigDecimal couponTotal;

    public static final String _taxTotal = "taxTotal";
    @Column(name = "tax_total", nullable = false)
    private BigDecimal taxTotal;

    public static final String _total = "total";
    @Column(name = "total", nullable = false)
    private BigDecimal total;

    public static final String _creditApplied = "creditApplied";
    @Column(name = "credit_applied", nullable = false)
    private BigDecimal creditApplied;

    public static final String _amountDue = "amountDue";
    @Column(name = "amount_due", nullable = false)
    private BigDecimal amountDue;

    public static final String _taxes = "taxes";
    @Column(name = "taxes", nullable = false, columnDefinition = "jsonb")
    @ColumnTransformer(write = "?::jsonb")
    private String taxes;

    public static final String _billedTo = "billedTo";
    @Column(name = "billed_to", nullable = false, columnDefinition = "jsonb")
    @ColumnTransformer(write = "?::jsonb")
    private String billedTo;

    public static final String _couponLabel = "couponLabel";
    @Column(name = "coupon_label")
    private String couponLabel;

    public static final String _couponCode = "couponCode";
    @Column(name = "coupon_code")
    private String couponCode;

    public static final String _issuedOn = "issuedOn";
    @Column(name = "issued_on", nullable = false)
    private LocalDate issuedOn;

    public static final String _dueOn = "dueOn";
    @Column(name = "due_on", nullable = false)
    private LocalDate dueOn;

    public static final String _paidAt = "paidAt";
    @Column(name = "paid_at")
    private OffsetDateTime paidAt;

    public static final String _voidedAt = "voidedAt";
    @Column(name = "voided_at")
    private OffsetDateTime voidedAt;

    public static final String _voidReason = "voidReason";
    @Column(name = "void_reason")
    private String voidReason;

    public static final String _attempts = "attempts";
    @Column(name = "attempts", nullable = false)
    private int attempts;

    public static final String _nextAttemptOn = "nextAttemptOn";
    @Column(name = "next_attempt_on")
    private LocalDate nextAttemptOn;

    public UUID getSubscriptionId() {
        return subscriptionId;
    }

    public void setSubscriptionId(UUID subscriptionId) {
        this.subscriptionId = subscriptionId;
    }

    public String getNumber() {
        return number;
    }

    public void setNumber(String number) {
        this.number = number;
    }

    public Kind getKind() {
        return kind;
    }

    public void setKind(Kind kind) {
        this.kind = kind;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public Subscription.Interval getBillingInterval() {
        return billingInterval;
    }

    public void setBillingInterval(Subscription.Interval billingInterval) {
        this.billingInterval = billingInterval;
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

    public String getCurrency() {
        return currency;
    }

    public void setCurrency(String currency) {
        this.currency = currency;
    }

    public BigDecimal getSubtotal() {
        return subtotal;
    }

    public void setSubtotal(BigDecimal subtotal) {
        this.subtotal = subtotal;
    }

    public BigDecimal getDiscountTotal() {
        return discountTotal;
    }

    public void setDiscountTotal(BigDecimal discountTotal) {
        this.discountTotal = discountTotal;
    }

    public BigDecimal getCouponTotal() {
        return couponTotal;
    }

    public void setCouponTotal(BigDecimal couponTotal) {
        this.couponTotal = couponTotal;
    }

    public BigDecimal getTaxTotal() {
        return taxTotal;
    }

    public void setTaxTotal(BigDecimal taxTotal) {
        this.taxTotal = taxTotal;
    }

    public BigDecimal getTotal() {
        return total;
    }

    public void setTotal(BigDecimal total) {
        this.total = total;
    }

    public BigDecimal getCreditApplied() {
        return creditApplied;
    }

    public void setCreditApplied(BigDecimal creditApplied) {
        this.creditApplied = creditApplied;
    }

    public BigDecimal getAmountDue() {
        return amountDue;
    }

    public void setAmountDue(BigDecimal amountDue) {
        this.amountDue = amountDue;
    }

    public String getTaxes() {
        return taxes;
    }

    public void setTaxes(String taxes) {
        this.taxes = taxes;
    }

    public String getBilledTo() {
        return billedTo;
    }

    public void setBilledTo(String billedTo) {
        this.billedTo = billedTo;
    }

    public String getCouponCode() {
        return couponCode;
    }

    public void setCouponCode(String couponCode) {
        this.couponCode = couponCode;
    }

    public LocalDate getIssuedOn() {
        return issuedOn;
    }

    public void setIssuedOn(LocalDate issuedOn) {
        this.issuedOn = issuedOn;
    }

    public LocalDate getDueOn() {
        return dueOn;
    }

    public void setDueOn(LocalDate dueOn) {
        this.dueOn = dueOn;
    }

    public OffsetDateTime getPaidAt() {
        return paidAt;
    }

    public void setPaidAt(OffsetDateTime paidAt) {
        this.paidAt = paidAt;
    }

    public OffsetDateTime getVoidedAt() {
        return voidedAt;
    }

    public void setVoidedAt(OffsetDateTime voidedAt) {
        this.voidedAt = voidedAt;
    }

    public String getVoidReason() {
        return voidReason;
    }

    public void setVoidReason(String voidReason) {
        this.voidReason = voidReason;
    }

    public int getAttempts() {
        return attempts;
    }

    public void setAttempts(int attempts) {
        this.attempts = attempts;
    }

    public LocalDate getNextAttemptOn() {
        return nextAttemptOn;
    }

    public void setNextAttemptOn(LocalDate nextAttemptOn) {
        this.nextAttemptOn = nextAttemptOn;
    }

    public String getCouponLabel() {
        return couponLabel;
    }

    public void setCouponLabel(String couponLabel) {
        this.couponLabel = couponLabel;
    }

    public static QueryBuilder<Invoice> query(EntityManager em) {
        return new QueryBuilder<>(em, Invoice.class);
    }
}
