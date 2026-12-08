package com.pointregister.billing.payment.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;



/** The organisation as a Paystack customer. */
@Entity
@Table(name = "paystack_customer")
public class PaystackCustomer extends OrganisationRecord {

    public static final String _customerCode = "customerCode";
    @Column(name = "customer_code", nullable = false)
    private String customerCode;

    public static final String _email = "email";
    @Column(name = "email")
    private String email;

    public String getCustomerCode() {
        return customerCode;
    }

    public void setCustomerCode(String customerCode) {
        this.customerCode = customerCode;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }

    public static QueryBuilder<PaystackCustomer> query(EntityManager em) {
        return new QueryBuilder<>(em, PaystackCustomer.class);
    }
}
