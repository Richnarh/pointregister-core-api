package com.pointregister.billing.payment.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

/** One try at paying an invoice: through Paystack (checkout, a renewal link, a saved card) or by bank transfer. Its id is the Paystack reference. */
@Entity
@Table(name = "payment")
public class Payment extends OrganisationRecord {
    public enum Source { CHECKOUT, LINK, RECURRING, BANK_TRANSFER }
    public enum Method { PAYSTACK_CARD, PAYSTACK_MOBILE_MONEY, BANK_TRANSFER }
    public enum Status { PENDING, SUCCEEDED, FAILED }

    public static final String _invoiceId = "invoiceId";
    @Column(name = "invoice_id", nullable = false)
    private UUID invoiceId;

    public static final String _source = "source";
    @Enumerated(EnumType.STRING)
    @Column(name = "source", nullable = false)
    private Source source;

    public static final String _method = "method";
    @Enumerated(EnumType.STRING)
    @Column(name = "method")
    private Method method;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    public static final String _amount = "amount";
    @Column(name = "amount", nullable = false)
    private BigDecimal amount;

    public static final String _currency = "currency";
    @Column(name = "currency", nullable = false)
    private String currency;

    public static final String _providerReference = "providerReference";
    @Column(name = "provider_reference")
    private String providerReference;

    public static final String _authorizationUrl = "authorizationUrl";
    @Column(name = "authorization_url")
    private String authorizationUrl;

    public static final String _channel = "channel";
    @Column(name = "channel")
    private String channel;

    public static final String _cardBrand = "cardBrand";
    @Column(name = "card_brand")
    private String cardBrand;

    public static final String _cardLast4 = "cardLast4";
    @Column(name = "card_last4")
    private String cardLast4;

    public static final String _mobileNetwork = "mobileNetwork";
    @Column(name = "mobile_network")
    private String mobileNetwork;

    public static final String _paidAt = "paidAt";
    @Column(name = "paid_at")
    private OffsetDateTime paidAt;

    public static final String _failureReason = "failureReason";
    @Column(name = "failure_reason")
    private String failureReason;

    public static final String _recordedBy = "recordedBy";
    @Column(name = "recorded_by")
    private String recordedBy;

    public UUID getInvoiceId() {
        return invoiceId;
    }

    public void setInvoiceId(UUID invoiceId) {
        this.invoiceId = invoiceId;
    }

    public Source getSource() {
        return source;
    }

    public void setSource(Source source) {
        this.source = source;
    }

    public Method getMethod() {
        return method;
    }

    public void setMethod(Method method) {
        this.method = method;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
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

    public String getProviderReference() {
        return providerReference;
    }

    public void setProviderReference(String providerReference) {
        this.providerReference = providerReference;
    }

    public String getAuthorizationUrl() {
        return authorizationUrl;
    }

    public void setAuthorizationUrl(String authorizationUrl) {
        this.authorizationUrl = authorizationUrl;
    }

    public String getChannel() {
        return channel;
    }

    public void setChannel(String channel) {
        this.channel = channel;
    }

    public String getCardBrand() {
        return cardBrand;
    }

    public void setCardBrand(String cardBrand) {
        this.cardBrand = cardBrand;
    }

    public String getCardLast4() {
        return cardLast4;
    }

    public void setCardLast4(String cardLast4) {
        this.cardLast4 = cardLast4;
    }

    public String getMobileNetwork() {
        return mobileNetwork;
    }

    public void setMobileNetwork(String mobileNetwork) {
        this.mobileNetwork = mobileNetwork;
    }

    public OffsetDateTime getPaidAt() {
        return paidAt;
    }

    public void setPaidAt(OffsetDateTime paidAt) {
        this.paidAt = paidAt;
    }

    public String getFailureReason() {
        return failureReason;
    }

    public void setFailureReason(String failureReason) {
        this.failureReason = failureReason;
    }

    public String getRecordedBy() {
        return recordedBy;
    }

    public void setRecordedBy(String recordedBy) {
        this.recordedBy = recordedBy;
    }

    public static QueryBuilder<Payment> query(EntityManager em) {
        return new QueryBuilder<>(em, Payment.class);
    }
}
