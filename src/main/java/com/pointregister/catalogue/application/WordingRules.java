package com.pointregister.catalogue.application;

import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import java.util.Locale;

/**
 * The checks on the public wording the platform console edits: a sector feature's title and sentence, and the landing
 * page's texts. Pure: no database.
 */
public final class WordingRules {
    public static final int TITLE_MAX = 80;
    public static final int DESCRIPTION_MAX = 300;
    public static final int SHORT_TEXT_MAX = 80;
    public static final int TEXT_MAX = 400;

    private WordingRules() {
    }

    /** A feature code as the path names it: trimmed, upper case. */
    public static String code(String code) {
        return code == null ? "" : code.strip().toUpperCase(Locale.ROOT);
    }

    /** A landing text key as the path names it: trimmed, lower case. */
    public static String key(String key) {
        return key == null ? "" : key.strip().toLowerCase(Locale.ROOT);
    }

    /** 400 {@code TITLE_INVALID}: 1 to 80 characters once trimmed, no control characters (as every text here). */
    public static String title(String title) {
        return text(title, TITLE_MAX, "The title", "TITLE_INVALID");
    }

    /** 400 {@code DESCRIPTION_INVALID}: 1 to 300 characters once trimmed. */
    public static String description(String description) {
        return text(description, DESCRIPTION_MAX, "The description", "DESCRIPTION_INVALID");
    }

    /** The longest value a landing text may have: 80 for a heading (a key ending {@code .eyebrow} or {@code .title}), else 400. */
    public static int maxFor(String key) {
        return key.endsWith(".eyebrow") || key.endsWith(".title") ? SHORT_TEXT_MAX : TEXT_MAX;
    }

    /** 400 {@code VALUE_INVALID}: 1 to {@link #maxFor} characters once trimmed. */
    public static String value(String key, String value) {
        return text(value, maxFor(key), "The text", "VALUE_INVALID");
    }

    /** 400 {@code VERSION_REQUIRED}; 409 {@code VERSION_CONFLICT} when it is not the one stored. */
    public static void version(Long sent, long stored) {
        if (sent == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (sent != stored) throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
    }

    /** 400 {@code SORT_ORDER_INVALID}: 0 to 100000. */
    public static int sortOrder(Integer sortOrder, int current) {
        if (sortOrder == null) return current;
        if (sortOrder < 0 || sortOrder > 100_000) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The order is a whole number from 0 to 100000.", "SORT_ORDER_INVALID");
        }
        return sortOrder;
    }

    private static String text(String value, int max, String what, String code) {
        String v = value == null ? "" : value.strip();
        // no control characters (PostgreSQL refuses NUL, and none belongs in a heading or a sentence)
        if (v.isEmpty() || v.length() > max || v.chars().anyMatch(Character::isISOControl)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, what + " is 1 to " + max + " characters.", code);
        }
        return v;
    }
}
