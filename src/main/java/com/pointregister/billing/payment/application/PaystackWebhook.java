package com.pointregister.billing.payment.application;

import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.utils.JavaUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Set;
import java.util.UUID;

/**
 * {@code POST /billing/paystack/webhook} (no sign-in; Paystack's signature is the permission). Each event is taken once
 * (its event and data id in {@code webhook_event}): a replay answers 200 and does nothing. A charge event is never
 * believed on its own: the payment is verified with Paystack first, so events arriving out of order or forged with an
 * old signature change nothing. Recording the event and applying it are one transaction: when Paystack can't be
 * reached, the payment isn't committed yet or Paystack doesn't say how it ended, nothing is kept and the error (502,
 * 503) makes Paystack send it again.
 */
@Service
public class PaystackWebhook {
    private static final Logger log = LoggerFactory.getLogger(PaystackWebhook.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    /** The events about a payment: each one is checked with Paystack's verify. */
    static final Set<String> CHARGE_EVENTS = Set.of("charge.success", "charge.failed");
    /** Events only noted (with their organisation and payment when known). */
    static final Set<String> RECORDED_EVENTS = Set.of("refund.processed", "refund.failed", "charge.dispute.create");

    private final PaystackApi paystack;
    private final PaymentService payments;
    private final CrudService cs;
    private final TransactionTemplate tx;

    PaystackWebhook(PaystackApi paystack, PaymentService payments, CrudService cs, PlatformTransactionManager transactions) {
        this.paystack = paystack;
        this.payments = payments;
        this.cs = cs;
        this.tx = new TransactionTemplate(transactions);
    }

    /** An event as received: the outcome noted on it (null for a replay or one that says nothing). */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public String receive(byte[] body, String signature) {
        if (!paystack.configured()) throw new ApiError(HttpStatus.NOT_FOUND, "Not found", "NOT_FOUND");
        if (!paystack.signedByPaystack(body, signature)) throw new ApiError(HttpStatus.UNAUTHORIZED, "Bad signature.", "SIGNATURE_INVALID");
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (RuntimeException e) {
            return null;
        }
        String event = PaymentRules.text(root.path("event").asString(null), 80);
        JsonNode data = root.path("data");
        String reference = PaymentRules.text(data.path("reference").asString(null), 100);
        // a refund names the transaction it refunds
        if (reference == null) reference = PaymentRules.text(data.path("transaction_reference").asString(null), 100);
        if (reference == null) reference = PaymentRules.text(data.path("transaction").path("reference").asString(null), 100);
        String dataId = PaymentRules.text(data.path("id").asString(null), 100);
        if (dataId == null) dataId = reference;
        if (event == null || dataId == null) return null;
        String ev = event, id = dataId, ref = reference;
        return SystemContext.run(() -> tx.execute(s -> process(ev, id, ref)));
    }

    private String process(String event, String dataId, String reference) {
        UUID eventId = JavaUtils.genId();
        int inserted = cs.sql("""
                        INSERT INTO webhook_event (id, provider, event, data_id, reference) VALUES (:id, 'PAYSTACK', :event, :data, NULLIF(:ref, ''))
                        ON CONFLICT (provider, event, data_id) DO NOTHING""")
                .param("id", eventId).param("event", event).param("data", dataId).param("ref", reference == null ? "" : reference).update();
        if (inserted == 0) return null;
        UUID paymentId = PaymentRules.reference(reference);
        UUID org = paymentId == null ? null : cs.sql("SELECT billing_payment_org(CAST(:r AS uuid))").param("r", paymentId)
                .list(r -> (UUID) r.get(0)).stream().filter(java.util.Objects::nonNull).findFirst().orElse(null);
        String outcome;
        if (RECORDED_EVENTS.contains(event)) {
            // refunds are made at Paystack's dashboard in this phase: noted against the payment, nothing changes
            outcome = "RECORDED";
        } else if (!CHARGE_EVENTS.contains(event)) {
            outcome = "IGNORED";
        } else if (org == null && paymentId != null) {
            // a reference of ours whose payment isn't committed yet (a renewal charge racing its own job): not kept, so
            // the error makes Paystack send it again
            throw new ApiError(HttpStatus.SERVICE_UNAVAILABLE, "Not ready for this payment yet. Send it again.", "PAYMENT_NOT_READY");
        } else if (org == null) {
            // not one of ours (another integration on the same Paystack account)
            outcome = "UNKNOWN_REFERENCE";
        } else {
            TenantSession.bind(cs.getEm(), org, null);
            PaystackApi.Transaction verified;
            try {
                verified = paystack.verify(paymentId.toString());
            } catch (PaystackApi.PaystackException e) {
                log.warn("A Paystack event could not be verified: left for Paystack to send again");
                throw new ApiError(HttpStatus.BAD_GATEWAY, "Paystack could not be reached. Send it again.", "PAYMENT_PROVIDER_ERROR");
            }
            PaymentService.Applied applied = payments.apply(org, paymentId, verified);
            if (applied == PaymentService.Applied.WAITING) {
                // Paystack doesn't say yet: not kept, so it is sent again
                throw new ApiError(HttpStatus.SERVICE_UNAVAILABLE, "The payment is not settled yet. Send it again.", "PAYMENT_NOT_READY");
            }
            outcome = applied.name();
        }
        if (org == null) {
            cs.sql("UPDATE webhook_event SET outcome = :outcome, processed_at = now() WHERE id = :id")
                    .param("outcome", outcome).param("id", eventId).update();
        } else {
            cs.sql("UPDATE webhook_event SET organisation_id = :org, payment_id = :pay, outcome = :outcome, processed_at = now() WHERE id = :id")
                    .param("org", org).param("pay", paymentId).param("outcome", outcome).param("id", eventId).update();
        }
        return outcome;
    }
}
