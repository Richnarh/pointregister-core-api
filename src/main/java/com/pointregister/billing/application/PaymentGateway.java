package com.pointregister.billing.application;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Collects an open invoice: the payments side (Paystack, V87) implements it. The renewal job calls {@link #collect} on
 * the due date and on each retry day, with the organisation bound. A charge that succeeds or fails is reported back
 * through {@link BillingLedger#paid} or {@link BillingLedger#failed}, at once or later (a webhook).
 * <p>
 * Until an implementation exists, {@link BillingCore} uses one that collects nothing: the invoice stays open, to be paid
 * by checkout or bank transfer.
 */
public interface PaymentGateway {

    /** What the job asks to be collected. */
    record InvoiceDue(UUID organisationId, UUID invoiceId, String number, BigDecimal amountDue, String currency, LocalDate dueOn,
                      int attempt, String billingEmail) {
    }

    enum Outcome {
        /** A charge was started on a saved card (its result comes through the ledger). */
        CHARGE_STARTED,
        /** No saved card can be charged: a payment link was sent instead. */
        LINK_SENT,
        /** Nothing was done (no gateway, or the organisation pays by bank transfer). */
        NOTHING
    }

    Outcome collect(InvoiceDue due);
}
