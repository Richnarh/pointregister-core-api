package com.pointregister.privacy.application;

import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Which version of each legal document is current, which one a person (or, for an owner, their organisation) still
 * has to accept, and the acceptance a sign-up must send. Pure: no database.
 * <ul>
 *   <li>The <b>current</b> version of a type is the newest published one in effect (effective date today or earlier).</li>
 *   <li>The <b>required</b> version is the newest in effect that needs acceptance (a material change). Accepting it, or
 *   any version that takes effect after it, satisfies it.</li>
 *   <li>Every person accepts the terms for themselves; an owner also accepts them for the organisation (which counts
 *   for their own too). The terms summarise privacy, cookies and the processing of customer data.</li>
 * </ul>
 */
public final class LegalRules {
    private LegalRules() {
    }

    /**
     * The legal document types. Only the terms are in use (a decision of 2026-12-14): they summarise privacy, cookies and
     * the processing of customer data. The others were withdrawn; their versions and acceptances stay on record.
     */
    public enum DocType {
        TERMS("Terms of Service"), PRIVACY("Privacy Policy"), COOKIES("Cookie Notice"), DPA("Data Processing Agreement");

        private final String title;

        DocType(String title) {
            this.title = title;
        }

        public String title() {
            return title;
        }

        /** The path segment: terms, privacy, cookies, dpa. */
        public String slug() {
            return name().toLowerCase(Locale.ROOT);
        }

        /** 404 {@code LEGAL_DOCUMENT_NOT_FOUND} for anything but terms, privacy, cookies, dpa (any letter case). */
        public static DocType parse(String text) {
            if (text != null) {
                for (DocType t : values()) if (t.name().equalsIgnoreCase(text.trim())) return t;
            }
            throw new ApiError(HttpStatus.NOT_FOUND, "Document not found", "LEGAL_DOCUMENT_NOT_FOUND");
        }

        /** Whether the type is still served, accepted and drafted (the terms). */
        public boolean inUse() {
            return this == TERMS;
        }

        /** {@link #parse}, and 404 {@code LEGAL_DOCUMENT_NOT_FOUND} for a withdrawn type too. */
        public static DocType parseInUse(String text) {
            DocType t = parse(text);
            if (!t.inUse()) throw new ApiError(HttpStatus.NOT_FOUND, "Document not found", "LEGAL_DOCUMENT_NOT_FOUND");
            return t;
        }
    }

    /** What a person accepts for themselves: the terms (with their privacy summary). */
    public static final Set<DocType> PERSONAL = Set.of(DocType.TERMS);
    /** What an owner accepts for the organisation: the terms (with how customer data is processed). */
    public static final Set<DocType> ORGANISATION = Set.of(DocType.TERMS);
    /** What a sign-up that creates an organisation sends. */
    public static final Set<DocType> AT_SIGNUP = Set.of(DocType.TERMS);
    /** The documents that can require acceptance (a withdrawn type's old rows never do). */
    public static final Set<DocType> ACCEPTABLE = Set.of(DocType.TERMS);
    /** The documents whose coming versions owners are told of. */
    public static final Set<DocType> ANNOUNCED = Set.of(DocType.TERMS);
    /** What a person joining an organisation (an invitation) sends. */
    public static final Set<DocType> AT_JOINING = PERSONAL;

    /** A published version (no body). */
    public record Doc(DocType type, String version, LocalDate effectiveAt, boolean requiresAcceptance, String summary,
                      OffsetDateTime publishedAt) {
    }

    /** One acceptance on record: by the person, and for an organisation when {@code organisationId} is set. */
    public record Accepted(DocType type, String version, UUID organisationId) {
    }

    /** A document still to accept: for the organisation (an owner, on its behalf) or for the person. */
    public record Need(Doc doc, boolean forOrganisation) {
    }

    /** One {@code {type, version}} a client sends. */
    public record Given(String type, String version) {
    }

    /** Newer first: the later effective date, then the later publication. */
    static final Comparator<Doc> NEWEST_FIRST = Comparator.comparing(Doc::effectiveAt)
            .thenComparing(Doc::publishedAt, Comparator.nullsFirst(Comparator.naturalOrder())).reversed();

    /** Whether a version is a draft ({@code 0.3-draft}). */
    public static boolean isDraft(String version) {
        return version != null && version.toLowerCase(java.util.Locale.ROOT).endsWith("-draft");
    }

    /**
     * The versions of {@code type} the public list shows: once a final version is published, the drafts are left out
     * (they stay on record, and a link to one still opens it).
     */
    public static List<Doc> listed(Collection<Doc> published, DocType type) {
        List<Doc> ofType = published.stream().filter(d -> d.type() == type).toList();
        boolean anyFinal = ofType.stream().anyMatch(d -> !isDraft(d.version()));
        return ofType.stream().filter(d -> !anyFinal || !isDraft(d.version())).sorted(NEWEST_FIRST).toList();
    }

    /** The newest version of {@code type} in effect on {@code today}. */
    public static Optional<Doc> current(Collection<Doc> published, DocType type, LocalDate today) {
        return published.stream().filter(d -> d.type() == type && !d.effectiveAt().isAfter(today)).min(NEWEST_FIRST);
    }

    /** The newest version of {@code type} in effect that needs acceptance, if any does. */
    public static Optional<Doc> required(Collection<Doc> published, DocType type, LocalDate today) {
        return published.stream().filter(d -> d.type() == type && d.requiresAcceptance() && !d.effectiveAt().isAfter(today))
                .min(NEWEST_FIRST);
    }

    /** Published versions that need acceptance and are not in effect yet (the banner before the date). */
    public static List<Doc> upcoming(Collection<Doc> published, LocalDate today) {
        return published.stream().filter(d -> d.requiresAcceptance() && d.effectiveAt().isAfter(today)).sorted(NEWEST_FIRST.reversed()).toList();
    }

    /** Every published version not in effect yet, soonest first (what owners are told of ahead). */
    public static List<Doc> coming(Collection<Doc> published, LocalDate today) {
        return published.stream().filter(d -> d.effectiveAt().isAfter(today)).sorted(NEWEST_FIRST.reversed()).toList();
    }

    /** The required version of each type that has one. */
    public static Map<DocType, Doc> requiredAll(Collection<Doc> published, LocalDate today) {
        Map<DocType, Doc> map = new EnumMap<>(DocType.class);
        for (DocType t : ACCEPTABLE) required(published, t, today).ifPresent(d -> map.put(t, d));
        return map;
    }

    /** Whether accepting {@code version} of a type covers {@code needed} (the same version, or one newer). */
    static boolean covers(Collection<Doc> published, DocType type, String version, Doc needed) {
        return published.stream().anyMatch(d -> d.type() == type && d.version().equals(version) && NEWEST_FIRST.compare(d, needed) <= 0);
    }

    /**
     * What is still to accept. {@code mine}: the person's acceptances (any organisation); {@code organisation}: those made
     * for the organisation signed in to (by any owner); {@code owner}: whether the person is an owner of it. The terms
     * appear once: for the organisation when an owner still has to accept them for it, which covers their own too.
     */
    public static List<Need> outstanding(Collection<Doc> published, LocalDate today, Collection<Accepted> mine,
                                         Collection<Accepted> organisation, boolean owner) {
        Map<DocType, Doc> required = requiredAll(published, today);
        List<Need> needs = new ArrayList<>();
        for (DocType t : DocType.values()) {
            Doc doc = required.get(t);
            if (doc == null) continue;
            boolean forOrganisation = owner && ORGANISATION.contains(t)
                    && organisation.stream().noneMatch(a -> a.type() == t && covers(published, t, a.version(), doc));
            boolean personal = PERSONAL.contains(t) && mine.stream().noneMatch(a -> a.type() == t && covers(published, t, a.version(), doc));
            if (forOrganisation) needs.add(new Need(doc, true));
            else if (personal) needs.add(new Need(doc, false));
        }
        return needs;
    }

    /**
     * Checks what a sign-up (or a person joining) sends: each of {@code needed} must be there (400
     * {@code TERMS_NOT_ACCEPTED}) with its current version or a newer published one (409 {@code TERMS_VERSION_STALE}).
     * A type with no published version yet is not asked for. Returns the version accepted of each needed type.
     */
    public static Map<DocType, String> checkGiven(Collection<Doc> published, LocalDate today, Collection<Given> given, Set<DocType> needed) {
        Map<DocType, String> sent = new EnumMap<>(DocType.class);
        if (given != null) {
            for (Given g : given) {
                if (g == null || g.type() == null || g.version() == null) continue;
                DocType t;
                try {
                    t = DocType.parse(g.type());
                } catch (ApiError e) {
                    continue;
                }
                sent.putIfAbsent(t, g.version().trim());
            }
        }
        Map<DocType, String> accepted = new LinkedHashMap<>();
        for (DocType t : DocType.values()) {
            if (!needed.contains(t)) continue;
            Doc current = current(published, t, today).orElse(null);
            if (current == null) continue;
            String version = sent.get(t);
            if (version == null) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Agree to the " + current.type().title() + " to continue.", "TERMS_NOT_ACCEPTED");
            }
            if (!covers(published, t, version, current)) {
                throw new ApiError(HttpStatus.CONFLICT, "The " + t.title() + " changed. Reload the page and agree to the new version.",
                        "TERMS_VERSION_STALE");
            }
            accepted.put(t, version);
        }
        return accepted;
    }

    /** Whether the person has already accepted the current version of each of {@code types} for themselves. */
    public static boolean hasAccepted(Collection<Doc> published, LocalDate today, Collection<Accepted> mine, Set<DocType> types) {
        for (DocType t : types) {
            Doc current = current(published, t, today).orElse(null);
            if (current == null) continue;
            if (mine.stream().noneMatch(a -> a.type() == t && covers(published, t, a.version(), current))) return false;
        }
        return true;
    }
}
