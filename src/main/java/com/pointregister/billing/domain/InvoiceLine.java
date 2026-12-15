package com.pointregister.billing.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.UUID;

/** A sector's charge (or credit, negative) on an invoice, with its discounts. */
@Entity
@Table(name = "invoice_line")
public class InvoiceLine extends OrganisationRecord {
    public static final String _oneOffChargeCode = "oneOffChargeCode";
    @Column(name = "one_off_charge_code")
    private String oneOffChargeCode;

    public static final String _quantity = "quantity";
    @Column(name = "quantity", nullable = false)
    private BigDecimal quantity = BigDecimal.ONE;

    public static final String _unitPrice = "unitPrice";
    @Column(name = "unit_price")
    private BigDecimal unitPrice;

    public static final String _lineDiscount = "lineDiscount";
    @Column(name = "line_discount", nullable = false)
    private BigDecimal lineDiscount = BigDecimal.ZERO;

    public static final String _taxable = "taxable";
    @Column(name = "taxable", nullable = false)
    private boolean taxable = true;

    public static final String _invoiceId = "invoiceId";
    @Column(name = "invoice_id", nullable = false)
    private UUID invoiceId;

    public static final String _subscriptionItemId = "subscriptionItemId";
    @Column(name = "subscription_item_id")
    private UUID subscriptionItemId;

    public static final String _sectorCode = "sectorCode";
    @Column(name = "sector_code")
    private String sectorCode;

    public static final String _tierCode = "tierCode";
    @Column(name = "tier_code")
    private String tierCode;

    public static final String _description = "description";
    @Column(name = "description", nullable = false)
    private String description;

    public static final String _periodStart = "periodStart";
    @Column(name = "period_start", nullable = false)
    private LocalDate periodStart;

    public static final String _periodEnd = "periodEnd";
    @Column(name = "period_end", nullable = false)
    private LocalDate periodEnd;

    public static final String _listAmount = "listAmount";
    @Column(name = "list_amount", nullable = false)
    private BigDecimal listAmount;

    public static final String _days = "days";
    @Column(name = "days", nullable = false)
    private int days;

    public static final String _periodDays = "periodDays";
    @Column(name = "period_days", nullable = false)
    private int periodDays;

    public static final String _discountPercent = "discountPercent";
    @Column(name = "discount_percent", nullable = false)
    private BigDecimal discountPercent;

    public static final String _discount = "discount";
    @Column(name = "discount", nullable = false)
    private BigDecimal discount;

    public static final String _couponDiscount = "couponDiscount";
    @Column(name = "coupon_discount", nullable = false)
    private BigDecimal couponDiscount;

    public static final String _amount = "amount";
    @Column(name = "amount", nullable = false)
    private BigDecimal amount;

    public static final String _sortOrder = "sortOrder";
    @Column(name = "sort_order", nullable = false)
    private int sortOrder;

    public UUID getInvoiceId() {
        return invoiceId;
    }

    public void setInvoiceId(UUID invoiceId) {
        this.invoiceId = invoiceId;
    }

    public UUID getSubscriptionItemId() {
        return subscriptionItemId;
    }

    public void setSubscriptionItemId(UUID subscriptionItemId) {
        this.subscriptionItemId = subscriptionItemId;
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

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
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

    public BigDecimal getListAmount() {
        return listAmount;
    }

    public void setListAmount(BigDecimal listAmount) {
        this.listAmount = listAmount;
    }

    public int getDays() {
        return days;
    }

    public void setDays(int days) {
        this.days = days;
    }

    public int getPeriodDays() {
        return periodDays;
    }

    public void setPeriodDays(int periodDays) {
        this.periodDays = periodDays;
    }

    public BigDecimal getDiscountPercent() {
        return discountPercent;
    }

    public void setDiscountPercent(BigDecimal discountPercent) {
        this.discountPercent = discountPercent;
    }

    public BigDecimal getDiscount() {
        return discount;
    }

    public void setDiscount(BigDecimal discount) {
        this.discount = discount;
    }

    public BigDecimal getCouponDiscount() {
        return couponDiscount;
    }

    public void setCouponDiscount(BigDecimal couponDiscount) {
        this.couponDiscount = couponDiscount;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public int getSortOrder() {
        return sortOrder;
    }

    public void setSortOrder(int sortOrder) {
        this.sortOrder = sortOrder;
    }

    public String getOneOffChargeCode() {
        return oneOffChargeCode;
    }

    public void setOneOffChargeCode(String oneOffChargeCode) {
        this.oneOffChargeCode = oneOffChargeCode;
    }

    public BigDecimal getQuantity() {
        return quantity;
    }

    public void setQuantity(BigDecimal quantity) {
        this.quantity = quantity;
    }

    public BigDecimal getUnitPrice() {
        return unitPrice;
    }

    public void setUnitPrice(BigDecimal unitPrice) {
        this.unitPrice = unitPrice;
    }

    public BigDecimal getLineDiscount() {
        return lineDiscount;
    }

    public void setLineDiscount(BigDecimal lineDiscount) {
        this.lineDiscount = lineDiscount;
    }

    public boolean isTaxable() {
        return taxable;
    }

    public void setTaxable(boolean taxable) {
        this.taxable = taxable;
    }

    public static QueryBuilder<InvoiceLine> query(EntityManager em) {
        return new QueryBuilder<>(em, InvoiceLine.class);
    }
}
