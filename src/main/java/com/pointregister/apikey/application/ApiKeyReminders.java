package com.pointregister.apikey.application;

import java.time.Duration;
import java.time.OffsetDateTime;

/**
 * When a key's owners are reminded of it: 14 and 3 days before it expires, and once it has expired (for a week after,
 * so a missed day still sends it); and when a key counts as idle (active, unused for 90 days). Pure: no database.
 */
public final class ApiKeyReminders {
    private ApiKeyReminders() {
    }

    /** Unused this long, an active key is flagged idle on the list. */
    public static final Duration IDLE_AFTER = Duration.ofDays(90);
    /** The earliest warning before expiry. */
    public static final Duration FIRST_WARNING = Duration.ofDays(14);
    static final Duration LAST_WARNING = Duration.ofDays(3);
    /** An expired key's notice is still sent this long after it expired. */
    static final Duration EXPIRED_NOTICE_WINDOW = Duration.ofDays(7);

    public enum Reminder {
        /** 14 days or less to go (more than 3). */
        EXPIRES_IN_14_DAYS,
        /** 3 days or less to go. */
        EXPIRES_IN_3_DAYS,
        EXPIRED
    }

    /** The reminder due for a key expiring at {@code expiresAt}, or null when none is. */
    public static Reminder due(OffsetDateTime expiresAt, OffsetDateTime now) {
        if (expiresAt == null) return null;
        if (!expiresAt.isAfter(now)) return expiresAt.isAfter(now.minus(EXPIRED_NOTICE_WINDOW)) ? Reminder.EXPIRED : null;
        if (!expiresAt.isAfter(now.plus(LAST_WARNING))) return Reminder.EXPIRES_IN_3_DAYS;
        if (!expiresAt.isAfter(now.plus(FIRST_WARNING))) return Reminder.EXPIRES_IN_14_DAYS;
        return null;
    }

    /** An active key not used for {@link #IDLE_AFTER} (never used: counted from its creation). */
    public static boolean idle(boolean active, OffsetDateTime lastUsedAt, OffsetDateTime createdAt, OffsetDateTime now) {
        OffsetDateTime since = lastUsedAt != null ? lastUsedAt : createdAt;
        return active && since != null && since.isBefore(now.minus(IDLE_AFTER));
    }

    /** The notification type of a reminder. */
    public static String type(Reminder r) {
        return r == Reminder.EXPIRED ? "API_KEY_EXPIRED" : "API_KEY_EXPIRING";
    }

    /**
     * The once-key: one notice per key, reminder and expiry date (a key given a new expiry is reminded again). The 14 and
     * 3 day warnings are separate notices.
     */
    public static String onceKey(java.util.UUID keyId, Reminder r, OffsetDateTime expiresAt) {
        return type(r) + ":" + keyId + ":" + r.name() + ":" + expiresAt.toInstant();
    }

    public static String title(Reminder r, String name) {
        return switch (r) {
            case EXPIRED -> "API key expired: " + name;
            case EXPIRES_IN_3_DAYS, EXPIRES_IN_14_DAYS -> "API key expires soon: " + name;
        };
    }

    public static String body(Reminder r, String name, String prefix, OffsetDateTime expiresAt) {
        String key = "The API key " + name + " (" + prefix + ")";
        return switch (r) {
            case EXPIRED -> key + " expired on " + expiresAt.toLocalDate() + ". Calls made with it are refused. Create a new key, "
                    + "or set a later expiry, and update the integration that used it.";
            case EXPIRES_IN_3_DAYS, EXPIRES_IN_14_DAYS -> key + " expires on " + expiresAt.toLocalDate() + ". Set a later expiry, "
                    + "or rotate it and give the integration the new key before then.";
        };
    }
}
