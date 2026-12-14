package com.pointregister.privacy.application;

import com.pointregister.exception.ApiError;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Locale;
import java.util.UUID;

/**
 * The clocks and checks of data requests (Act 843): access, correction and deletion are answered within 40 days of the
 * request (s.35), an objection within 21 (s.39). Reminders go 7 and 2 days before the due date, and once it has
 * passed. Pure: no database.
 */
public final class DataRequestRules {
    private DataRequestRules() {
    }

    public static final Duration ANSWER_WITHIN = Duration.ofDays(40);
    public static final Duration OBJECTION_WITHIN = Duration.ofDays(21);
    static final Duration FIRST_REMINDER = Duration.ofDays(7);
    static final Duration LAST_REMINDER = Duration.ofDays(2);
    /** A request may be logged as received up to a year back (one that arrived by post, logged late). */
    static final Duration RECEIVED_BACK_AT_MOST = Duration.ofDays(365);
    /** Closed requests are kept this long, then deleted. */
    public static final Duration KEEP_CLOSED = Duration.ofDays(3 * 365);

    public enum Reminder { DUE_IN_7_DAYS, DUE_IN_2_DAYS, OVERDUE }

    /** When an answer is due: 21 days after receipt for an objection, 40 for anything else. */
    public static OffsetDateTime dueAt(String type, OffsetDateTime receivedAt) {
        return receivedAt.plus("OBJECTION".equals(type) ? OBJECTION_WITHIN : ANSWER_WITHIN);
    }

    /** The reminder due for an open request, or null. */
    public static Reminder due(OffsetDateTime dueAt, OffsetDateTime now) {
        if (dueAt == null) return null;
        if (!dueAt.isAfter(now)) return Reminder.OVERDUE;
        if (!dueAt.isAfter(now.plus(LAST_REMINDER))) return Reminder.DUE_IN_2_DAYS;
        if (!dueAt.isAfter(now.plus(FIRST_REMINDER))) return Reminder.DUE_IN_7_DAYS;
        return null;
    }

    public static String type(Reminder r) {
        return r == Reminder.OVERDUE ? "DATA_REQUEST_OVERDUE" : "DATA_REQUEST_DUE";
    }

    /** One notice per request, reminder and due date. */
    public static String onceKey(UUID id, Reminder r, OffsetDateTime dueAt) {
        return "DATA_REQUEST:" + id + ":" + r.name() + ":" + dueAt.toInstant();
    }

    public static String title(Reminder r) {
        return r == Reminder.OVERDUE ? "Data request overdue" : "Data request due soon";
    }

    public static String body(Reminder r, String type, String requester, OffsetDateTime dueAt) {
        String what = "The " + type.toLowerCase(Locale.ROOT) + " request from " + requester;
        return r == Reminder.OVERDUE
                ? what + " was due on " + dueAt.toLocalDate() + ". Answer it now: the law gives 40 days (21 for an objection)."
                : what + " is due on " + dueAt.toLocalDate() + ". Answer it, or record why it is refused, before then.";
    }

    /** Days left until due (negative once overdue), counted in whole days. */
    public static long daysLeft(OffsetDateTime dueAt, OffsetDateTime now) {
        return Math.floorDiv(Duration.between(now, dueAt).toHours(), 24);
    }

    // ---- checks

    /** 400 {@code REQUESTER_NAME_INVALID}: 1 to 160 characters. */
    public static String requesterName(String name) {
        String n = JavaUtils.trimToNull(name);
        if (n == null || n.length() > 160) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give the requester's name (at most 160 characters).", "REQUESTER_NAME_INVALID");
        }
        return n;
    }

    /** 400 {@code REQUESTER_CONTACT_INVALID}: at most 254 characters. */
    public static String contact(String contact) {
        String c = JavaUtils.trimToNull(contact);
        if (c != null && c.length() > 254) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The contact is too long (at most 254 characters).", "REQUESTER_CONTACT_INVALID");
        }
        return c;
    }

    /** 400 {@code DETAILS_INVALID}: at most 4,000 characters. */
    public static String details(String details) {
        String d = JavaUtils.trimToNull(details);
        if (d != null && d.length() > 4000) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The details are too long (at most 4,000 characters).", "DETAILS_INVALID");
        }
        return d;
    }

    /** 400 {@code OUTCOME_INVALID}: at most 4,000 characters. */
    public static String outcome(String outcome) {
        String o = JavaUtils.trimToNull(outcome);
        if (o != null && o.length() > 4000) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The outcome is too long (at most 4,000 characters).", "OUTCOME_INVALID");
        }
        return o;
    }

    /** 400 {@code RECEIVED_AT_INVALID}: not in the future, at most a year back. Null: now. */
    public static OffsetDateTime receivedAt(OffsetDateTime receivedAt, OffsetDateTime now) {
        if (receivedAt == null) return now;
        if (receivedAt.isAfter(now.plusMinutes(5)) || receivedAt.isBefore(now.minus(RECEIVED_BACK_AT_MOST))) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The date received must be today or earlier, within the last year.", "RECEIVED_AT_INVALID");
        }
        return receivedAt;
    }

    /** 400 {@code TYPE_INVALID} for a type outside {@code allowed}. */
    public static <E extends Enum<E>> E type(String type, Class<E> allowed) {
        if (type != null) {
            for (E e : allowed.getEnumConstants()) if (e.name().equalsIgnoreCase(type.trim())) return e;
        }
        throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the kind of request.", "TYPE_INVALID");
    }

    /**
     * A status change: 400 {@code STATUS_INVALID} (unknown, or back to OPEN); 409 {@code DATA_REQUEST_CLOSED} once done
     * or refused; 400 {@code OUTCOME_REQUIRED} to close without saying what was done.
     */
    public static String transition(String from, String to, String outcome) {
        if (to == null) return from;
        String t = to.trim().toUpperCase(Locale.ROOT);
        if (!t.equals("OPEN") && !t.equals("IN_PROGRESS") && !t.equals("DONE") && !t.equals("REFUSED")) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose a valid status.", "STATUS_INVALID");
        }
        if (t.equals(from)) return from;
        if (from.equals("DONE") || from.equals("REFUSED")) {
            throw new ApiError(HttpStatus.CONFLICT, "This request is closed.", "DATA_REQUEST_CLOSED");
        }
        if (t.equals("OPEN")) throw new ApiError(HttpStatus.BAD_REQUEST, "A request in progress cannot go back to open.", "STATUS_INVALID");
        if ((t.equals("DONE") || t.equals("REFUSED")) && JavaUtils.trimToNull(outcome) == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Say what was done, or why the request is refused.", "OUTCOME_REQUIRED");
        }
        return t;
    }

    public static boolean closed(String status) {
        return "DONE".equals(status) || "REFUSED".equals(status);
    }
}
