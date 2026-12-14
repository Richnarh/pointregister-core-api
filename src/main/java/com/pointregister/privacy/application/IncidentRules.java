package com.pointregister.privacy.application;

import com.pointregister.exception.ApiError;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The checks of a security incident record and its notices (s.31 of Act 843), and the starting wording of each notice.
 * Pure: no database. The runbook is docs/BREACH-RUNBOOK.md.
 */
public final class IncidentRules {
    private IncidentRules() {
    }

    /** Affected organisations are told within this long of confirming a breach (section 4 of the terms; Legal to confirm). */
    public static final java.time.Duration CUSTOMER_NOTICE_WITHIN = java.time.Duration.ofHours(48);

    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]{1,64}@[^@\\s]{1,190}\\.[^@\\s]{2,}$");

    public static final List<PlatformPrivacyService.NoticeTemplate> TEMPLATES = List.of(
            new PlatformPrivacyService.NoticeTemplate("DPC", "Personal data breach notification: Point Register",
                    """
                    To the Data Protection Commission, Ghana.

                    Point Register (registration number [number]) reports a personal data breach under section 31 of the Data Protection Act, 2012 (Act 843).

                    What happened: [what happened, and how it was found]
                    When: found on [date and time]; confirmed on [date and time]
                    Data affected: [the kinds of personal data]
                    People affected: [about how many, and who they are]
                    Organisations affected: [how many customer organisations]
                    What we have done: [containment and fixes]
                    What we are doing next: [further steps]
                    Contact: [name], privacy@pointregister.com"""),
            new PlatformPrivacyService.NoticeTemplate("CUSTOMER", "Security incident affecting your organisation's data",
                    """
                    We are writing to tell you about a security incident that affects your organisation's data in Point Register.

                    What happened: [what happened]
                    When: [when it happened, and when we found it]
                    Your data affected: [which records or files]
                    What we have done: [containment and fixes]
                    What you should do: [for example: ask your members to change their passwords; check recent activity in the audit log]

                    As the controller of this data, you may need to tell the people it concerns. We will help, and we will keep you
                    informed. Reply to this email or write to privacy@pointregister.com with any questions."""),
            new PlatformPrivacyService.NoticeTemplate("INDIVIDUAL", "A security incident may affect your personal data",
                    """
                    We are writing to tell you about a security incident at Point Register that may affect your personal data.

                    What happened: [what happened]
                    Your data affected: [which details]
                    What we have done: [containment and fixes]
                    What you can do: [for example: change your password; watch for unexpected emails asking for your details]

                    You can ask us about your data at privacy@pointregister.com, and you have the right to complain to the
                    Data Protection Commission, Ghana."""));

    static String title(String title) {
        String t = JavaUtils.trimToNull(title);
        if (t == null || t.length() > 200) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the incident a title (at most 200 characters).", "TITLE_INVALID");
        return t;
    }

    static String description(String description) {
        String d = JavaUtils.trimToNull(description);
        if (d == null || d.length() > 20000) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Describe what happened (at most 20,000 characters).", "DESCRIPTION_INVALID");
        }
        return d;
    }

    static String text(String text, int max, String code) {
        String t = JavaUtils.trimToNull(text);
        if (t != null && t.length() > max) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + max + " characters.", code);
        return t;
    }

    static Integer people(Integer people) {
        if (people != null && people < 0) throw new ApiError(HttpStatus.BAD_REQUEST, "The number of people can't be negative.", "PEOPLE_AFFECTED_INVALID");
        return people;
    }

    /** Not in the future. */
    static OffsetDateTime foundAt(OffsetDateTime foundAt) {
        if (foundAt == null || foundAt.isAfter(AppTime.now().plusMinutes(5))) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Say when it was found (not in the future).", "FOUND_AT_INVALID");
        }
        return foundAt;
    }

    /** Not before it was found, not in the future. */
    static OffsetDateTime confirmedAt(OffsetDateTime confirmedAt, OffsetDateTime foundAt) {
        if (confirmedAt.isAfter(AppTime.now().plusMinutes(5)) || foundAt != null && confirmedAt.isBefore(foundAt)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The confirmation is after it was found, and not in the future.", "CONFIRMED_AT_INVALID");
        }
        return confirmedAt;
    }

    /** OPEN, CONTAINED or CLOSED; never back to OPEN once contained. */
    static String status(String to, String from) {
        if (to == null) return from;
        String t = to.trim().toUpperCase(Locale.ROOT);
        if (!t.equals("OPEN") && !t.equals("CONTAINED") && !t.equals("CLOSED")) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose OPEN, CONTAINED or CLOSED.", "STATUS_INVALID");
        }
        if (t.equals("OPEN") && !from.equals("OPEN")) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A contained incident does not go back to open.", "STATUS_INVALID");
        }
        return t;
    }

    static String audience(String audience) {
        String a = audience == null ? "" : audience.trim().toUpperCase(Locale.ROOT);
        if (!a.equals("DPC") && !a.equals("CUSTOMER") && !a.equals("INDIVIDUAL")) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose who the notice is for: DPC, CUSTOMER or INDIVIDUAL.", "AUDIENCE_INVALID");
        }
        return a;
    }

    static String subject(String subject) {
        String s = JavaUtils.trimToNull(subject);
        if (s == null || s.length() > 200) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the notice a subject (at most 200 characters).", "SUBJECT_INVALID");
        return s;
    }

    static String body(String body) {
        String b = JavaUtils.trimToNull(body);
        if (b == null || b.length() > 20000) throw new ApiError(HttpStatus.BAD_REQUEST, "Write the notice (at most 20,000 characters).", "BODY_INVALID");
        return b;
    }

    /** INDIVIDUAL: an email, required; DPC: an email, optional; CUSTOMER: none (the owners are told). */
    static String recipient(String audience, String recipient) {
        String r = JavaUtils.trimToNull(recipient);
        if (audience.equals("CUSTOMER")) return null;
        if (r == null) {
            if (audience.equals("INDIVIDUAL")) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the person's email.", "RECIPIENT_INVALID");
            return null;
        }
        if (r.length() > 254 || !EMAIL.matcher(r).matches()) throw new ApiError(HttpStatus.BAD_REQUEST, "That is not an email address.", "RECIPIENT_INVALID");
        return r;
    }
}
