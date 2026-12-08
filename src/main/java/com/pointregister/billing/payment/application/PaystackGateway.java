package com.pointregister.billing.payment.application;

import com.pointregister.billing.application.BillingLedger;
import com.pointregister.billing.application.PaymentGateway;
import com.pointregister.billing.domain.Invoice;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.EmailService;
import com.pointregister.notification.TextMessages;
import com.pointregister.utils.AppTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * The renewal job's collector (inside the job's transaction, the organisation bound, its subscription locked): a charge
 * on the saved card when there is one that has not expired; otherwise a payment link (cards and mobile money), emailed to
 * the billing email and the members who manage billing, and texted to their verified phones. Without Paystack configured
 * it does nothing (the invoice waits for a checkout or a bank transfer).
 */
@Component
class PaystackGateway implements PaymentGateway {
    private static final Logger log = LoggerFactory.getLogger(PaystackGateway.class);
    static final int REPLAYED_AFTER_DAYS = 7;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

    private final PaystackApi paystack;
    private final PaymentService payments;
    private final BillingLedger ledger;
    private final EmailService email;
    private final TextMessages texts;

    PaystackGateway(PaystackApi paystack, PaymentService payments, BillingLedger ledger, EmailService email, TextMessages texts) {
        this.paystack = paystack;
        this.payments = payments;
        this.ledger = ledger;
        this.email = email;
        this.texts = texts;
    }

    @Override
    public Outcome collect(InvoiceDue due) {
        if (!paystack.configured()) return Outcome.NOTHING;
        // retries end five days after the due date: an older day is a renewal replayed for the past (the demo's history)
        if (due.dueOn() != null && due.dueOn().isBefore(AppTime.today().minusDays(REPLAYED_AFTER_DAYS))) return Outcome.NOTHING;
        BillingLedger.Payable p = ledger.payable(due.organisationId(), due.invoiceId());
        if (p.status() != Invoice.Status.OPEN || p.amountDue() == null || p.amountDue().signum() <= 0) return Outcome.NOTHING;
        PaymentService.Contacts to = payments.contacts(due.organisationId(), p.billingEmail());
        String payer = to.emails().isEmpty() ? null : to.emails().getFirst();
        if (payer == null) return Outcome.NOTHING;
        PaymentService.Applied charged = payments.chargeSavedCard(due.organisationId(), p, payer);
        // a charge Paystack refused outright (a card it no longer takes): a link instead
        if (charged != null && charged != PaymentService.Applied.REFUSED) return Outcome.CHARGE_STARTED;
        PaymentService.Checkout link;
        try {
            link = payments.link(due.organisationId(), p, payer);
        } catch (ApiError e) {
            log.warn("A renewal link could not be made ({})", e.getDetails());
            return Outcome.NOTHING;
        }
        String amount = p.currency() + " " + p.amountDue().toPlainString();
        String due_ = p.dueOn() == null ? "" : ", due " + DAY.format(p.dueOn());
        String subject = "Pay invoice " + p.number() + " (" + amount + ")";
        String text = "Your Point Register invoice " + p.number() + " for " + amount + due_ + " is ready to pay.\n\n"
                + "Pay by card or mobile money here:\n" + link.authorizationUrl() + "\n\n"
                + "The link works without signing in. Once paid, the receipt is under Settings, Billing.\n";
        String sms = "Point Register: invoice " + p.number() + " for " + amount + " is due. Pay by mobile money or card: " + link.authorizationUrl();
        afterCommit(() -> {
            for (String e : to.emails()) {
                try {
                    email.builder().to(e).subject(subject).textContent(text).send();
                } catch (RuntimeException ex) {
                    log.warn("A renewal link email could not be sent");
                }
            }
            for (String phone : to.phones()) {
                try {
                    texts.sendNotice(phone, sms);
                } catch (RuntimeException ex) {
                    log.warn("A renewal link text could not be sent");
                }
            }
        });
        return Outcome.LINK_SENT;
    }

    /** Sent once the job's transaction commits: a rolled-back run sends nothing. */
    private static void afterCommit(Runnable r) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    r.run();
                }
            });
        } else {
            r.run();
        }
    }
}
