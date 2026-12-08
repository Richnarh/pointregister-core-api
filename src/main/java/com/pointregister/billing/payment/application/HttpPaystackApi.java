package com.pointregister.billing.payment.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Paystack's REST API with the secret key ({@code pointregister.paystack.secret-key}; test keys outside production).
 * Never logs the key, a card's authorisation code or a response body.
 */
@Component
class HttpPaystackApi implements PaystackApi {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private final String secretKey;
    private final String publicKey;
    private final String callbackUrl;
    private final String baseUrl;
    private final HttpClient http;

    HttpPaystackApi(@Value("${pointregister.paystack.secret-key:}") String secretKey,
                    @Value("${pointregister.paystack.public-key:}") String publicKey,
                    @Value("${pointregister.paystack.callback-url:${app.web-url}/settings/billing/paid}") String callbackUrl,
                    @Value("${pointregister.paystack.base-url:https://api.paystack.co}") String baseUrl) {
        this.secretKey = secretKey == null ? "" : secretKey.strip();
        this.publicKey = publicKey == null || publicKey.isBlank() ? null : publicKey.strip();
        this.callbackUrl = callbackUrl;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    @Override
    public boolean signedByPaystack(byte[] body, String signature) {
        return configured() && PaymentRules.validSignature(secretKey, body, signature);
    }

    @Override
    public boolean configured() {
        return !secretKey.isEmpty();
    }

    @Override
    public String publicKey() {
        return publicKey;
    }

    @Override
    public String callbackUrl() {
        return callbackUrl;
    }

    @Override
    public Initialized initialize(String email, long amountMinor, String currency, String reference, List<String> channels,
                                  Map<String, Object> metadata) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("email", email);
        body.put("amount", amountMinor);
        body.put("currency", currency);
        body.put("reference", reference);
        body.put("channels", channels);
        body.put("callback_url", callbackUrl);
        body.put("metadata", metadata);
        JsonNode data = call("POST", "/transaction/initialize", body);
        return new Initialized(text(data, "authorization_url"), text(data, "access_code"), text(data, "reference"));
    }

    @Override
    public Transaction verify(String reference) {
        return transaction(call("GET", "/transaction/verify/" + URLEncoder.encode(reference, StandardCharsets.UTF_8), null));
    }

    @Override
    public Transaction chargeAuthorization(String email, long amountMinor, String currency, String authorizationCode, String reference,
                                           Map<String, Object> metadata) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("email", email);
        body.put("amount", amountMinor);
        body.put("currency", currency);
        body.put("authorization_code", authorizationCode);
        body.put("reference", reference);
        body.put("metadata", metadata);
        return transaction(call("POST", "/transaction/charge_authorization", body));
    }

    @Override
    public void deactivateAuthorization(String authorizationCode) {
        call("POST", "/customer/deactivate_authorization", Map.of("authorization_code", authorizationCode));
    }

    /** A transaction from Paystack's {@code data} (verify, charge_authorization, and the webhook's event). */
    static Transaction transaction(JsonNode d) {
        JsonNode a = d.path("authorization");
        Authorization auth = a.isMissingNode() || a.isNull() || text(a, "authorization_code") == null ? null
                : new Authorization(text(a, "authorization_code"), text(a, "signature"), text(a, "channel"), text(a, "brand"), text(a, "card_type"),
                text(a, "last4"), integer(a, "exp_month"), integer(a, "exp_year"), text(a, "bank"), a.path("reusable").asBoolean(false));
        JsonNode c = d.path("customer");
        Customer customer = c.isMissingNode() || c.isNull() || text(c, "customer_code") == null ? null
                : new Customer(text(c, "customer_code"), text(c, "email"));
        String paid = text(d, "paid_at");
        if (paid == null) paid = text(d, "paidAt");
        OffsetDateTime paidAt;
        try {
            paidAt = paid == null ? null : OffsetDateTime.parse(paid);
        } catch (RuntimeException e) {
            paidAt = null;
        }
        return new Transaction(text(d, "id"), text(d, "status"), text(d, "reference"), d.path("amount").asLong(0), text(d, "currency"),
                text(d, "channel"), paidAt, text(d, "gateway_response"), auth, customer);
    }

    private JsonNode call(String method, String path, Object body) {
        if (!configured()) throw new PaystackException("Paystack is not configured", true);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(TIMEOUT)
                .header("Authorization", "Bearer " + secretKey).header("Accept", "application/json");
        if (body == null) {
            b.GET();
        } else {
            b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        }
        HttpResponse<String> response;
        try {
            response = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (java.io.IOException e) {
            throw new PaystackException("Paystack could not be reached");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PaystackException("Interrupted while calling Paystack");
        }
        JsonNode root;
        try {
            root = JSON.readTree(response.body());
        } catch (RuntimeException e) {
            throw new PaystackException("Paystack answered " + response.statusCode() + " with no readable body", response.statusCode() < 500);
        }
        if (response.statusCode() >= 300 || !root.path("status").asBoolean(false)) {
            String message = text(root, "message");
            // a 5xx may have been half done; a 4xx or status false was refused outright
            throw new PaystackException("Paystack refused the request (" + response.statusCode() + (message == null ? "" : ": " + message) + ")",
                    response.statusCode() < 500);
        }
        return root.path("data");
    }

    private static String text(JsonNode n, String field) {
        JsonNode v = n.path(field);
        if (v.isMissingNode() || v.isNull()) return null;
        String s = v.asString();
        return s == null || s.isBlank() ? null : s;
    }

    private static Integer integer(JsonNode n, String field) {
        String s = text(n, field);
        try {
            return s == null ? null : Integer.valueOf(s.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
