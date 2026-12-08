package com.pointregister.billing.payment.application;

import com.pointregister.billing.payment.domain.Payment;
import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** The payments side's rules: Paystack's signature, amounts in minor units, channels and cards. No Spring, no database. */
public final class PaymentRules {
    /** What checkout offers: cards and mobile money (MTN, Telecel, AirtelTigo). */
    public static final List<String> CHANNELS = List.of("card", "mobile_money");

    private PaymentRules() {
    }

    /** {@code x-paystack-signature}: the HMAC-SHA512 of the raw body with the secret key, in hex; compared in constant time. */
    public static boolean validSignature(String secretKey, byte[] body, String signature) {
        if (secretKey == null || secretKey.isBlank() || body == null || signature == null || signature.isBlank()) return false;
        try {
            Mac mac = Mac.getInstance("HmacSHA512");
            mac.init(new SecretKeySpec(secretKey.getBytes(StandardCharsets.UTF_8), "HmacSHA512"));
            byte[] expected = HexFormat.of().formatHex(mac.doFinal(body)).getBytes(StandardCharsets.UTF_8);
            byte[] given = signature.strip().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
            return MessageDigest.isEqual(expected, given);
        } catch (Exception e) {
            return false;
        }
    }

    /** An amount in the currency's minor unit (pesewas): 12.50 is 1250. Amounts have at most 2 decimals. */
    public static long minor(BigDecimal amount) {
        return amount.setScale(2, RoundingMode.UNNECESSARY).movePointRight(2).longValueExact();
    }

    /** Minor units back to an amount: 1250 is 12.50. */
    public static BigDecimal major(long minor) {
        return BigDecimal.valueOf(minor).movePointLeft(2).setScale(2, RoundingMode.UNNECESSARY);
    }

    /** Whether what Paystack took is what the payment was for: the same amount in the same currency. */
    public static boolean matches(BigDecimal amount, String currency, long paidMinor, String paidCurrency) {
        return amount != null && currency != null && paidCurrency != null && minor(amount) == paidMinor
                && currency.equalsIgnoreCase(paidCurrency.strip());
    }

    /** The payment method a Paystack channel stands for: mobile money, else a card. */
    public static Payment.Method method(String channel) {
        return channel != null && channel.toLowerCase(Locale.ROOT).contains("mobile_money") ? Payment.Method.PAYSTACK_MOBILE_MONEY
                : Payment.Method.PAYSTACK_CARD;
    }

    /** Whether a saved card can still be charged on {@code today}: valid through the end of its expiry month. */
    public static boolean expired(Integer expMonth, Integer expYear, LocalDate today) {
        if (expMonth == null || expYear == null || expMonth < 1 || expMonth > 12) return false;
        return YearMonth.of(expYear, expMonth).isBefore(YearMonth.from(today));
    }

    /** A card worth saving for renewals: a reusable card authorisation (mobile money is approved each time). */
    public static boolean saveable(PaystackApi.Authorization a) {
        return a != null && a.reusable() && a.authorizationCode() != null && (a.channel() == null || "card".equalsIgnoreCase(a.channel()));
    }

    /** A Paystack reference this side made (a payment id); null for anything else. */
    public static UUID reference(String value) {
        if (value == null) return null;
        try {
            return UUID.fromString(value.strip());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** A card's last four digits as stored, or null. */
    public static String last4(String value) {
        return value != null && value.strip().matches("[0-9]{4}") ? value.strip() : null;
    }

    /** Text cut to {@code max} characters, or null when blank. */
    public static String text(String value, int max) {
        if (value == null || value.isBlank()) return null;
        String v = value.strip();
        return v.length() > max ? v.substring(0, max) : v;
    }

    /** A bank transfer's amount: above 0, at most 2 decimals. 400 {@code AMOUNT_INVALID}. */
    public static BigDecimal amount(BigDecimal value) {
        if (value == null || value.signum() <= 0 || value.stripTrailingZeros().scale() > 2) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give the amount paid, above 0 with at most 2 decimals.", "AMOUNT_INVALID");
        }
        return value.setScale(2, RoundingMode.UNNECESSARY);
    }
}
