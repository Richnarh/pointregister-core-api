package com.pointregister.billing.application;

import com.pointregister.billing.domain.Invoice;
import com.pointregister.billing.domain.Subscription;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.notification.application.NotificationService;
import com.pointregister.access.application.AccessService;
import com.pointregister.utils.AppTime;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * Where payments land: the payments side (Paystack checkout, its webhook, recurring charges, bank transfers marked paid
 * by the platform) reports each payment of an invoice here, with the organisation already bound. Paying an invoice
 * makes its lines in grace or read only active again.
 */
@Service
public class BillingLedger {
    private final CrudService cs;
    private final BillingCore core;
    private final AccessService access;
    private final NotificationService notices;

    BillingLedger(CrudService cs, BillingCore core, AccessService access, NotificationService notices) {
        this.cs = cs;
        this.core = core;
        this.access = access;
        this.notices = notices;
    }

    /** A payment that succeeded. {@code method}: how it was paid, which becomes the subscription's method when it has none. */
    public record PaymentRecord(BigDecimal amount, String currency, Subscription.Method method, String reference, OffsetDateTime paidAt) {
    }

    /** What the invoice holds for a payment to be checked against. */
    public record Payable(UUID organisationId, UUID invoiceId, String number, Invoice.Status status, BigDecimal total, BigDecimal amountDue,
                          String currency, java.time.LocalDate dueOn, String billingEmail) {
    }

    /** The invoice as the payments side needs it (checkout, a webhook). 404 {@code INVOICE_NOT_FOUND}. */
    @Transactional(readOnly = true, noRollbackFor = ApiError.class)
    public Payable payable(UUID organisationId, UUID invoiceId) {
        Invoice inv = invoice(organisationId, invoiceId);
        Subscription s = core.find(organisationId);
        return new Payable(organisationId, inv.getId(), inv.getNumber(), inv.getStatus(), inv.getTotal(), inv.getAmountDue(), inv.getCurrency(),
                inv.getDueOn(), s == null ? null : s.getBillingEmail());
    }

    /**
     * Marks the invoice paid. Paying a PAID invoice again does nothing (a replayed webhook); 409 {@code INVOICE_NOT_OPEN}
     * for a VOID or UNCOLLECTIBLE one; 400 {@code PAYMENT_AMOUNT_MISMATCH} when the amount or currency differ from what is due.
     * Returns whether the invoice changed.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public boolean paid(UUID organisationId, UUID invoiceId, PaymentRecord payment) {
        Invoice inv = invoice(organisationId, invoiceId);
        // the subscription first, then the invoice: the renewal job locks in the same order
        Subscription s = core.lock(organisationId);
        cs.getEm().refresh(inv, LockModeType.PESSIMISTIC_WRITE);
        if (inv.getStatus() == Invoice.Status.PAID) return false;
        if (inv.getStatus() != Invoice.Status.OPEN) {
            throw new ApiError(HttpStatus.CONFLICT, "This invoice is not open for payment.", "INVOICE_NOT_OPEN");
        }
        if (payment.amount() == null || payment.amount().compareTo(inv.getAmountDue()) != 0 || !inv.getCurrency().equals(payment.currency())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The payment does not match the amount due (" + inv.getCurrency() + " "
                    + inv.getAmountDue().toPlainString() + ").", "PAYMENT_AMOUNT_MISMATCH");
        }
        inv.setStatus(Invoice.Status.PAID);
        inv.setPaidAt(payment.paidAt() == null ? AppTime.now() : payment.paidAt());
        inv.setNextAttemptOn(null);
        cs.save(inv);
        if (s.getPaymentMethod() == null && payment.method() != null) {
            s.setPaymentMethod(payment.method());
            cs.save(s);
        }
        core.activatePaid(organisationId, inv);
        return true;
    }

    /** A charge that failed: the billing admins are told (once per invoice and attempt); the job tries again on its retry days. */
    @Transactional(noRollbackFor = ApiError.class)
    public void failed(UUID organisationId, UUID invoiceId, String reason) {
        Invoice inv = invoice(organisationId, invoiceId);
        if (inv.getStatus() != Invoice.Status.OPEN) return;
        var to = access.recipients(organisationId, "BILLING_MANAGE", java.util.List.of(), java.util.List.of(), java.util.List.of())
                .stream().map(AccessService.Recipient::membershipId).toList();
        String why = reason == null || reason.isBlank() ? "" : " (" + reason.strip() + ")";
        notices.publish(NotificationService.Event.of("BILLING_PAYMENT_FAILED", organisationId, to, "Payment failed: " + inv.getNumber(),
                        "We could not take " + inv.getCurrency() + " " + inv.getAmountDue().toPlainString() + " for invoice " + inv.getNumber() + why
                                + ". Pay it from Billing, or update the payment method, before the grace period ends.")
                .about("invoice", inv.getId(), "/settings/billing/invoices/" + inv.getId())
                .once("BILLING_PAYMENT_FAILED:" + inv.getId() + ":" + inv.getAttempts()));
    }

    private Invoice invoice(UUID org, UUID id) {
        Invoice inv = Invoice.query(cs.getEm()).where(Invoice._organisationId, org).andWhere(Invoice._id, id)
                .andWhereIsNull(Invoice._deletedAt).execute();
        if (inv == null) throw new ApiError(HttpStatus.NOT_FOUND, "Invoice not found", "INVOICE_NOT_FOUND");
        return inv;
    }
}
