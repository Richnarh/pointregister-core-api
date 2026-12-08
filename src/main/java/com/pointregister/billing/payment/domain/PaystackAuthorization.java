package com.pointregister.billing.payment.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.util.UUID;

/** A saved card: a reusable Paystack authorisation the renewals charge; one is the default. */
@Entity
@Table(name = "paystack_authorization")
public class PaystackAuthorization extends OrganisationRecord {

    public static final String _customerId = "customerId";
    @Column(name = "customer_id", nullable = false)
    private UUID customerId;

    public static final String _authorizationCode = "authorizationCode";
    @com.pointregister.audit.AuditIgnore
    @Column(name = "authorization_code", nullable = false)
    private String authorizationCode;

    public static final String _signature = "signature";
    @Column(name = "signature")
    private String signature;

    public static final String _channel = "channel";
    @Column(name = "channel", nullable = false)
    private String channel;

    public static final String _brand = "brand";
    @Column(name = "brand")
    private String brand;

    public static final String _last4 = "last4";
    @Column(name = "last4")
    private String last4;

    public static final String _expMonth = "expMonth";
    @Column(name = "exp_month")
    private Integer expMonth;

    public static final String _expYear = "expYear";
    @Column(name = "exp_year")
    private Integer expYear;

    public static final String _bank = "bank";
    @Column(name = "bank")
    private String bank;

    public static final String _email = "email";
    @Column(name = "email")
    private String email;

    public static final String _isDefault = "isDefault";
    @Column(name = "is_default", nullable = false)
    private boolean isDefault = false;

    public UUID getCustomerId() {
        return customerId;
    }

    public void setCustomerId(UUID customerId) {
        this.customerId = customerId;
    }

    public String getAuthorizationCode() {
        return authorizationCode;
    }

    public void setAuthorizationCode(String authorizationCode) {
        this.authorizationCode = authorizationCode;
    }

    public String getSignature() {
        return signature;
    }

    public void setSignature(String signature) {
        this.signature = signature;
    }

    public String getChannel() {
        return channel;
    }

    public void setChannel(String channel) {
        this.channel = channel;
    }

    public String getBrand() {
        return brand;
    }

    public void setBrand(String brand) {
        this.brand = brand;
    }

    public String getLast4() {
        return last4;
    }

    public void setLast4(String last4) {
        this.last4 = last4;
    }

    public Integer getExpMonth() {
        return expMonth;
    }

    public void setExpMonth(Integer expMonth) {
        this.expMonth = expMonth;
    }

    public Integer getExpYear() {
        return expYear;
    }

    public void setExpYear(Integer expYear) {
        this.expYear = expYear;
    }

    public String getBank() {
        return bank;
    }

    public void setBank(String bank) {
        this.bank = bank;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public boolean isDefault() {
        return isDefault;
    }

    public void setIsDefault(boolean isDefault) {
        this.isDefault = isDefault;
    }

    public static QueryBuilder<PaystackAuthorization> query(EntityManager em) {
        return new QueryBuilder<>(em, PaystackAuthorization.class);
    }
}
