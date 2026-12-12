package com.pointregister.apikey.application;

import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.regex.Pattern;

/** The developer docs' share links: their checks, tokens and state. Pure: no database. */
public final class DeveloperShareRules {
    private DeveloperShareRules() {
    }

    public static final int LABEL_MAX = 80;
    public static final int MIN_DAYS = 1;
    public static final int MAX_DAYS = 30;
    public static final int DEFAULT_DAYS = 7;
    private static final String ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
    private static final Pattern TOKEN = Pattern.compile("^[A-Za-z0-9]{32}$");
    private static final SecureRandom RANDOM = new SecureRandom();

    public enum State { ACTIVE, EXPIRED, REVOKED }

    /** 400 {@code LABEL_INVALID}: 1 to 80 characters once trimmed, no control characters. */
    public static String label(String label) {
        String v = label == null ? "" : label.strip();
        if (v.isEmpty() || v.length() > LABEL_MAX || v.chars().anyMatch(Character::isISOControl)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give the link a label of 1 to " + LABEL_MAX + " characters.", "LABEL_INVALID",
                    java.util.Map.of("field", "label"));
        }
        return v;
    }

    /** 400 {@code EXPIRY_INVALID}: 1 to 30 days; none sent: 7. */
    public static int days(Integer days) {
        if (days == null) return DEFAULT_DAYS;
        if (days < MIN_DAYS || days > MAX_DAYS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A link lasts 1 to 30 days.", "EXPIRY_INVALID", java.util.Map.of("field", "expiresInDays"));
        }
        return days;
    }

    /** A new token: 32 random letters and digits. */
    public static String newToken() {
        StringBuilder sb = new StringBuilder(32);
        for (int i = 0; i < 32; i++) sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        return sb.toString();
    }

    /** True for something shaped like a token; anything else is not looked up. */
    public static boolean looksLikeToken(String token) {
        return token != null && TOKEN.matcher(token).matches();
    }

    /** The SHA-256 of a token, in hex: all that is stored. */
    public static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static State state(OffsetDateTime expiresAt, OffsetDateTime revokedAt, OffsetDateTime now) {
        if (revokedAt != null) return State.REVOKED;
        return expiresAt.isAfter(now) ? State.ACTIVE : State.EXPIRED;
    }
}
