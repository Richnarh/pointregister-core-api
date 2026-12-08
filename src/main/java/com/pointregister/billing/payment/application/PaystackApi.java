package com.pointregister.billing.payment.application;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * The Paystack calls the payments side makes (amounts in the currency's minor unit: pesewas). {@link HttpPaystackApi}
 * talks to Paystack; unit tests give their own.
 */
public interface PaystackApi {

    /** Whether a secret key is set: without one, checkout and charges answer 503 {@code PAYMENTS_UNAVAILABLE}. */
    boolean configured();

    /** The public key, for the client's inline checkout (null when none is set). */
    String publicKey();

    /** The page Paystack sends the payer back to (it adds {@code ?reference=}). */
    String callbackUrl();

    /**
     * Whether a webhook's body was signed by Paystack: its {@code x-paystack-signature} is the HMAC-SHA512 of the raw
     * body with the secret key (false when no key is set).
     */
    boolean signedByPaystack(byte[] body, String signature);

    /** {@code POST /transaction/initialize}: a transaction to pay on Paystack's page. */
    Initialized initialize(String email, long amountMinor, String currency, String reference, List<String> channels, Map<String, Object> metadata);

    /** {@code GET /transaction/verify/{reference}}: where the transaction stands. */
    Transaction verify(String reference);

    /** {@code POST /transaction/charge_authorization}: a charge on a saved card. */
    Transaction chargeAuthorization(String email, long amountMinor, String currency, String authorizationCode, String reference,
                                    Map<String, Object> metadata);

    /** {@code POST /customer/deactivate_authorization}: the card can't be charged again. */
    void deactivateAuthorization(String authorizationCode);

    record Initialized(String authorizationUrl, String accessCode, String reference) {
    }

    /**
     * A transaction as Paystack reports it. {@code status}: success, failed, abandoned, ongoing, pending, processing,
     * queued, reversed or send_otp and the like (a charge still waiting for the payer).
     */
    record Transaction(String id, String status, String reference, long amountMinor, String currency, String channel, OffsetDateTime paidAt,
                       String gatewayResponse, Authorization authorization, Customer customer) {
        public boolean succeeded() {
            return "success".equalsIgnoreCase(status);
        }

        public boolean failed() {
            return "failed".equalsIgnoreCase(status) || "reversed".equalsIgnoreCase(status);
        }
    }

    /** The card or wallet a transaction used; {@code reusable}: it can be charged again. */
    record Authorization(String authorizationCode, String signature, String channel, String brand, String cardType, String last4, Integer expMonth,
                         Integer expYear, String bank, boolean reusable) {
    }

    record Customer(String customerCode, String email) {
    }

    /**
     * Paystack could not be reached or refused the call. {@code refused}: Paystack answered and said no (nothing was
     * done); otherwise it may or may not have acted (a timeout), so its outcome is asked for again later.
     */
    class PaystackException extends RuntimeException {
        private final boolean refused;

        public PaystackException(String message) {
            this(message, false);
        }

        public PaystackException(String message, boolean refused) {
            super(message);
            this.refused = refused;
        }

        public boolean refused() {
            return refused;
        }
    }
}
