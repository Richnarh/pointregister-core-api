package com.pointregister.billing.payment.application;

import com.pointregister.billing.payment.domain.Payment;
import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The payments side's pure rules, Paystack's transaction as parsed, the receipt's wording and the webhook's gate. */
class PaymentRulesTest {
    private static final String SECRET = "sk_test_unit_only";

    private static String sign(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA512");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
        return HexFormat.of().formatHex(mac.doFinal(body));
    }

    @Test
    void theSignatureIsTheHmacSha512OfTheRawBody() throws Exception {
        byte[] body = "{\"event\":\"charge.success\",\"data\":{\"id\":1}}".getBytes(StandardCharsets.UTF_8);
        String sig = sign(SECRET, body);
        assertThat(PaymentRules.validSignature(SECRET, body, sig)).isTrue();
        assertThat(PaymentRules.validSignature(SECRET, body, sig.toUpperCase())).as("hex in capitals").isTrue();
        assertThat(PaymentRules.validSignature(SECRET, body, " " + sig + " ")).isTrue();
        // another key, a changed body, nothing at all
        assertThat(PaymentRules.validSignature("sk_test_other", body, sig)).isFalse();
        assertThat(PaymentRules.validSignature(SECRET, "{\"event\":\"charge.success\",\"data\":{\"id\":2}}".getBytes(StandardCharsets.UTF_8), sig))
                .isFalse();
        assertThat(PaymentRules.validSignature(SECRET, body, null)).isFalse();
        assertThat(PaymentRules.validSignature(SECRET, body, "")).isFalse();
        assertThat(PaymentRules.validSignature("", body, sig)).isFalse();
        assertThat(PaymentRules.validSignature(null, body, sig)).isFalse();
        assertThat(PaymentRules.validSignature(SECRET, null, sig)).isFalse();
    }

    @Test
    void amountsGoToPesewasAndBack() {
        assertThat(PaymentRules.minor(new BigDecimal("535.00"))).isEqualTo(53500);
        assertThat(PaymentRules.minor(new BigDecimal("12.5"))).isEqualTo(1250);
        assertThat(PaymentRules.minor(new BigDecimal("1"))).isEqualTo(100);
        assertThat(PaymentRules.major(53500)).isEqualByComparingTo("535.00");
        assertThat(PaymentRules.major(1)).isEqualByComparingTo("0.01");
        assertThatThrownBy(() -> PaymentRules.minor(new BigDecimal("1.005"))).isInstanceOf(ArithmeticException.class);
    }

    @Test
    void aPaymentMatchesOnlyItsAmountInItsCurrency() {
        assertThat(PaymentRules.matches(new BigDecimal("535.00"), "GHS", 53500, "GHS")).isTrue();
        assertThat(PaymentRules.matches(new BigDecimal("535.00"), "GHS", 53500, "ghs ")).isTrue();
        assertThat(PaymentRules.matches(new BigDecimal("535.00"), "GHS", 53499, "GHS")).isFalse();
        assertThat(PaymentRules.matches(new BigDecimal("535.00"), "GHS", 53500, "USD")).isFalse();
        assertThat(PaymentRules.matches(new BigDecimal("535.00"), "GHS", 53500, null)).isFalse();
        assertThat(PaymentRules.matches(null, "GHS", 53500, "GHS")).isFalse();
    }

    @Test
    void theChannelGivesTheMethod() {
        assertThat(PaymentRules.method("mobile_money")).isEqualTo(Payment.Method.PAYSTACK_MOBILE_MONEY);
        assertThat(PaymentRules.method("card")).isEqualTo(Payment.Method.PAYSTACK_CARD);
        assertThat(PaymentRules.method(null)).isEqualTo(Payment.Method.PAYSTACK_CARD);
    }

    @Test
    void aCardIsGoodThroughTheEndOfItsExpiryMonth() {
        LocalDate today = LocalDate.of(2026, 12, 8);
        assertThat(PaymentRules.expired(12, 2026, today)).isFalse();
        assertThat(PaymentRules.expired(11, 2026, today)).isTrue();
        assertThat(PaymentRules.expired(1, 2027, today)).isFalse();
        assertThat(PaymentRules.expired(null, 2020, today)).as("unknown: tried").isFalse();
        assertThat(PaymentRules.expired(13, 2020, today)).isFalse();
    }

    @Test
    void onlyAReusableCardIsSaved() {
        assertThat(PaymentRules.saveable(auth("card", true))).isTrue();
        assertThat(PaymentRules.saveable(auth(null, true))).isTrue();
        assertThat(PaymentRules.saveable(auth("card", false))).isFalse();
        assertThat(PaymentRules.saveable(auth("mobile_money", true))).as("mobile money is approved each time").isFalse();
        assertThat(PaymentRules.saveable(null)).isFalse();
        assertThat(PaymentRules.saveable(new PaystackApi.Authorization(null, "SIG", "card", "visa", null, "4081", 12, 2030, null, true))).isFalse();
    }

    private static PaystackApi.Authorization auth(String channel, boolean reusable) {
        return new PaystackApi.Authorization("AUTH_x", "SIG_x", channel, "visa", "visa ", "4081", 12, 2030, "TEST BANK", reusable);
    }

    @Test
    void referencesTextAndAmounts() {
        UUID id = UUID.randomUUID();
        assertThat(PaymentRules.reference(id.toString())).isEqualTo(id);
        assertThat(PaymentRules.reference(" " + id + " ")).isEqualTo(id);
        assertThat(PaymentRules.reference("T123456789")).isNull();
        assertThat(PaymentRules.reference(null)).isNull();
        assertThat(PaymentRules.last4("4081")).isEqualTo("4081");
        assertThat(PaymentRules.last4("40811")).isNull();
        assertThat(PaymentRules.last4("x081")).isNull();
        assertThat(PaymentRules.text("  abcdef ", 3)).isEqualTo("abc");
        assertThat(PaymentRules.text("   ", 3)).isNull();
        assertThat(PaymentRules.amount(new BigDecimal("535"))).isEqualByComparingTo("535.00");
        assertThat(PaymentRules.amount(new BigDecimal("535.500"))).isEqualByComparingTo("535.50");
        for (BigDecimal bad : new BigDecimal[]{null, BigDecimal.ZERO, new BigDecimal("-1"), new BigDecimal("1.005")}) {
            assertThatThrownBy(() -> PaymentRules.amount(bad)).isInstanceOf(ApiError.class).extracting("details").isEqualTo("AMOUNT_INVALID");
        }
    }

    @Test
    void paystacksTransactionIsReadFromItsData() {
        String json = """
                {"id": 4099260516, "status": "success", "reference": "0193f0a2-1111-7000-8000-000000000001", "amount": 53500,
                 "currency": "GHS", "channel": "card", "paid_at": "2026-12-08T09:15:03.000Z", "gateway_response": "Approved",
                 "authorization": {"authorization_code": "AUTH_abc", "signature": "SIG_abc", "channel": "card", "brand": "visa",
                                   "card_type": "visa ", "last4": "4081", "exp_month": "12", "exp_year": "2030", "bank": "TEST BANK",
                                   "reusable": true},
                 "customer": {"customer_code": "CUS_abc", "email": "billing@example.test"}}""";
        PaystackApi.Transaction t = HttpPaystackApi.transaction(JsonMapper.builder().build().readTree(json));
        assertThat(t.succeeded()).isTrue();
        assertThat(t.failed()).isFalse();
        assertThat(t.id()).isEqualTo("4099260516");
        assertThat(t.amountMinor()).isEqualTo(53500);
        assertThat(t.currency()).isEqualTo("GHS");
        assertThat(t.paidAt()).isEqualTo(OffsetDateTime.parse("2026-12-08T09:15:03Z"));
        assertThat(t.authorization().authorizationCode()).isEqualTo("AUTH_abc");
        assertThat(t.authorization().expMonth()).isEqualTo(12);
        assertThat(t.authorization().expYear()).isEqualTo(2030);
        assertThat(t.authorization().reusable()).isTrue();
        assertThat(t.customer().customerCode()).isEqualTo("CUS_abc");

        PaystackApi.Transaction abandoned = HttpPaystackApi.transaction(JsonMapper.builder().build().readTree("""
                {"id": 1, "status": "abandoned", "reference": "r", "amount": 100, "currency": "GHS", "authorization": {}, "paid_at": null}"""));
        assertThat(abandoned.succeeded()).isFalse();
        assertThat(abandoned.failed()).as("abandoned: still waiting, never failed").isFalse();
        assertThat(abandoned.authorization()).isNull();
        assertThat(abandoned.paidAt()).isNull();
        assertThat(new PaystackApi.Transaction("1", "reversed", "r", 1, "GHS", null, null, null, null, null).failed()).isTrue();
    }

    @Test
    void theReceiptSaysHowItWasPaid() {
        assertThat(PaymentService.receiptNumber("PR-INV-2026-000123")).isEqualTo("PR-RCT-2026-000123");
        assertThat(PaymentService.methodLabel(view(Payment.Method.PAYSTACK_CARD, "visa", "4081", null))).isEqualTo("Card (visa ending 4081)");
        assertThat(PaymentService.methodLabel(view(Payment.Method.PAYSTACK_CARD, null, "4081", null))).isEqualTo("Card (ending 4081)");
        assertThat(PaymentService.methodLabel(view(Payment.Method.PAYSTACK_CARD, "visa", null, null))).isEqualTo("Card (visa)");
        assertThat(PaymentService.methodLabel(view(Payment.Method.PAYSTACK_CARD, null, null, null))).isEqualTo("Card");
        assertThat(PaymentService.methodLabel(view(Payment.Method.PAYSTACK_MOBILE_MONEY, null, null, "MTN"))).isEqualTo("Mobile money (MTN)");
        assertThat(PaymentService.methodLabel(view(Payment.Method.BANK_TRANSFER, null, null, null))).isEqualTo("Bank transfer");
        assertThat(PaymentService.methodLabel(view(null, null, null, null))).isEqualTo("Paystack");
    }

    private static PaymentService.PaymentView view(Payment.Method m, String brand, String last4, String network) {
        return new PaymentService.PaymentView(UUID.randomUUID(), UUID.randomUUID(), "PR-INV-2026-000001", Payment.Source.CHECKOUT, m,
                Payment.Status.SUCCEEDED, BigDecimal.TEN, "GHS", null, null, brand, last4, network, OffsetDateTime.now(), null, null,
                OffsetDateTime.now(), 0);
    }

    @Test
    void theConversionRateIsAPercentWithOneDecimal() {
        assertThat(PlatformPaymentService.rate(0, 0)).isEqualByComparingTo("0.0");
        assertThat(PlatformPaymentService.rate(1, 3)).isEqualByComparingTo("33.3");
        assertThat(PlatformPaymentService.rate(2, 3)).isEqualByComparingTo("66.7");
        assertThat(PlatformPaymentService.rate(4, 4)).isEqualByComparingTo("100.0");
    }

    @Test
    void theWebhookTakesOnlySignedEventsWhilePaystackIsSetUp() throws Exception {
        byte[] body = "{\"event\":\"charge.success\",\"data\":{}}".getBytes(StandardCharsets.UTF_8);
        PaystackWebhook off = new PaystackWebhook(new Stub(""), null, null, org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class));
        assertThatThrownBy(() -> off.receive(body, sign(SECRET, body))).isInstanceOf(ApiError.class).extracting("details").isEqualTo("NOT_FOUND");
        PaystackWebhook on = new PaystackWebhook(new Stub(SECRET), null, null, org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class));
        assertThatThrownBy(() -> on.receive(body, sign("sk_test_forged", body))).isInstanceOf(ApiError.class).extracting("details")
                .isEqualTo("SIGNATURE_INVALID");
        // signed, but nothing to take: no data id or reference, or no JSON at all (200, nothing done)
        assertThat(on.receive(body, sign(SECRET, body))).isNull();
        byte[] junk = "not json".getBytes(StandardCharsets.UTF_8);
        assertThat(on.receive(junk, sign(SECRET, junk))).isNull();
    }

    /** Paystack configured with {@code secret} (blank: not configured); every call refused. */
    private record Stub(String secret) implements PaystackApi {
        public boolean configured() {
            return !secret.isBlank();
        }

        public String publicKey() {
            return null;
        }

        public String callbackUrl() {
            return null;
        }

        public boolean signedByPaystack(byte[] body, String signature) {
            return configured() && PaymentRules.validSignature(secret, body, signature);
        }

        public Initialized initialize(String e, long a, String c, String r, List<String> ch, Map<String, Object> m) {
            throw new PaystackException("no");
        }

        public Transaction verify(String reference) {
            throw new PaystackException("no");
        }

        public Transaction chargeAuthorization(String e, long a, String c, String code, String r, Map<String, Object> m) {
            throw new PaystackException("no");
        }

        public void deactivateAuthorization(String code) {
            throw new PaystackException("no");
        }
    }
}
