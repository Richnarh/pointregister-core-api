package com.pointregister.privacy.application;

import com.pointregister.audit.application.AuditService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.privacy.application.LegalRules.Accepted;
import com.pointregister.privacy.application.LegalRules.Doc;
import com.pointregister.privacy.application.LegalRules.DocType;
import com.pointregister.privacy.application.LegalRules.Given;
import com.pointregister.privacy.application.LegalRules.Need;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import com.pointregister.utils.RequestContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Acceptance of the legal documents: at sign-up (the owner, for the organisation), on joining an organisation (for
 * themselves), and again after a material change. Every acceptance is kept with the time, address, browser and channel
 * (append-only for the API), and audited ({@code LEGAL_ACCEPTED}).
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class LegalAcceptances {
    public static final String OWNER_ROLE = "OWNER";

    private final CrudService cs;
    private final LegalDocuments documents;
    private final AuditService audit;

    public LegalAcceptances(CrudService cs, LegalDocuments documents, AuditService audit) {
        this.cs = cs;
        this.documents = documents;
        this.audit = audit;
    }

    /** {@code onBehalfOfOrganisation}: an owner accepting the terms and the dpa for the organisation. */
    public record AcceptRequest(List<Given> documents, Boolean onBehalfOfOrganisation) {
    }

    public record NeedView(String type, String title, String version, LocalDate effectiveAt, String summary, boolean forOrganisation) {
    }

    /**
     * {@code GET /me/legal}: {@code required}, what must be accepted before anything else (each request answers 451 until
     * then); {@code upcoming}, changes announced and not in effect yet (the banner); {@code owner}, whether the person
     * accepts for the organisation.
     */
    public record LegalStatus(List<NeedView> required, List<NeedView> upcoming, boolean owner) {
    }

    // ---- sign-up and joining (in the caller's transaction)

    /** Checks what a sign-up or a person joining sends (400 TERMS_NOT_ACCEPTED, 409 TERMS_VERSION_STALE); nothing is written. */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true, noRollbackFor = ApiError.class)
    public Map<DocType, String> check(List<Given> given, Set<DocType> needed) {
        return LegalRules.checkGiven(documents.published(), AppTime.today(), given, needed);
    }

    /**
     * Records a sign-up's acceptance: the terms and the dpa for the new organisation, the privacy policy for the person.
     * The organisation and the person must be bound in this transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void recordAtSignup(UUID userId, UUID organisationId, Map<DocType, String> accepted) {
        Map<DocType, String> written = new LinkedHashMap<>();
        accepted.forEach((type, version) -> {
            insert(userId, LegalRules.ORGANISATION.contains(type) ? organisationId : null, type, version);
            written.put(type, version);
        });
        if (!written.isEmpty()) auditAccepted(organisationId, userId, written, true);
    }

    /** Records what a person joining an organisation accepted, for themselves. */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void recordForPerson(UUID userId, UUID organisationId, Map<DocType, String> accepted) {
        accepted.forEach((type, version) -> insert(userId, null, type, version));
        if (!accepted.isEmpty()) auditAccepted(organisationId, userId, accepted, false);
    }

    /** Whether the person (bound in this transaction) has accepted the current version of each type for themselves. */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true, noRollbackFor = ApiError.class)
    public boolean hasAccepted(UUID userId, Set<DocType> types) {
        return LegalRules.hasAccepted(documents.published(), AppTime.today(), acceptances(userId, null).mine(), types);
    }

    // ---- signed in

    /** What the signed-in person, and for an owner their organisation, still has to accept. Empty almost always. */
    public List<Need> outstanding(RequestContext ctx) {
        List<Doc> published = documents.published();
        LocalDate today = AppTime.today();
        // nothing in effect needs acceptance: no query (the common case, on every request)
        if (LegalRules.requiredAll(published, today).isEmpty()) return List.of();
        Mine m = acceptances(ctx.userId(), ctx.organisationId());
        return LegalRules.outstanding(published, today, m.mine(), m.organisation(), OWNER_ROLE.equals(ctx.role()));
    }

    /** {@code GET /me/legal}. */
    public LegalStatus status() {
        RequestContext ctx = RequestContext.current();
        boolean owner = OWNER_ROLE.equals(ctx.role());
        List<NeedView> required = outstanding(ctx).stream().map(LegalAcceptances::view).toList();
        List<NeedView> upcoming = LegalRules.upcoming(documents.published(), AppTime.today()).stream()
                .filter(d -> LegalRules.PERSONAL.contains(d.type()) || owner && LegalRules.ORGANISATION.contains(d.type()))
                .map(d -> view(new Need(d, owner && LegalRules.ORGANISATION.contains(d.type()))))
                .toList();
        return new LegalStatus(required, upcoming, owner);
    }

    /**
     * {@code POST /me/legal/accept}: records the documents accepted, the terms and the dpa for the organisation when an
     * owner accepts on its behalf. Each version must be the current one or one announced after it. 400
     * {@code LEGAL_DOCUMENTS_REQUIRED}, {@code LEGAL_DOCUMENT_INVALID} (cookies; the dpa without the organisation); 403
     * {@code OWNER_ONLY}; 409 {@code TERMS_VERSION_STALE}.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public LegalStatus accept(AcceptRequest in) {
        RequestContext ctx = RequestContext.current();
        boolean forOrganisation = in != null && Boolean.TRUE.equals(in.onBehalfOfOrganisation());
        if (in == null || in.documents() == null || in.documents().isEmpty()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Say which documents you accept.", "LEGAL_DOCUMENTS_REQUIRED");
        }
        if (forOrganisation && !OWNER_ROLE.equals(ctx.role())) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Only an owner accepts these for the organisation.", "OWNER_ONLY");
        }
        List<Doc> published = documents.published();
        LocalDate today = AppTime.today();
        Map<DocType, String> accepted = new LinkedHashMap<>();
        for (Given g : in.documents()) {
            if (g == null || g.type() == null || g.version() == null) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Each document needs its type and version.", "LEGAL_DOCUMENT_INVALID");
            }
            DocType type = DocType.parse(g.type());
            boolean allowed = forOrganisation ? LegalRules.PERSONAL.contains(type) || LegalRules.ORGANISATION.contains(type)
                    : LegalRules.PERSONAL.contains(type);
            if (!allowed) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "The " + type.title() + " is not accepted this way.", "LEGAL_DOCUMENT_INVALID");
            }
            Doc current = LegalRules.current(published, type, today).orElse(null);
            String version = g.version().trim();
            boolean known = published.stream().anyMatch(d -> d.type() == type && d.version().equals(version));
            if (!known || current != null && !LegalRules.covers(published, type, version, current)) {
                throw new ApiError(HttpStatus.CONFLICT, "The " + type.title() + " changed. Reload it and accept the new version.",
                        "TERMS_VERSION_STALE");
            }
            accepted.put(type, version);
        }
        accepted.forEach((type, version) -> insert(ctx.userId(),
                forOrganisation && LegalRules.ORGANISATION.contains(type) ? ctx.organisationId() : null, type, version));
        auditAccepted(ctx.organisationId(), ctx.userId(), accepted, forOrganisation);
        cs.flush();
        return status();
    }

    // ---- helpers

    private record Mine(List<Accepted> mine, List<Accepted> organisation) {
    }

    private Mine acceptances(UUID userId, UUID organisationId) {
        List<Accepted> mine = new ArrayList<>();
        List<Accepted> organisation = new ArrayList<>();
        cs.sql("""
                        SELECT user_id, organisation_id, type, version FROM legal_acceptance
                        WHERE user_id = :user OR (CAST(:org AS uuid) IS NOT NULL AND organisation_id = CAST(:org AS uuid))""")
                .param("user", userId).param("org", organisationId == null ? null : organisationId.toString())
                .list(r -> {
                    UUID org = (UUID) r.get("organisation_id");
                    Accepted a = new Accepted(DocType.valueOf(r.getString("type")), r.getString("version"), org);
                    if (userId.equals(r.get("user_id"))) mine.add(a);
                    if (organisationId != null && organisationId.equals(org)) organisation.add(a);
                    return a;
                });
        return new Mine(mine, organisation);
    }

    private void insert(UUID userId, UUID organisationId, DocType type, String version) {
        HttpServletRequest http = currentRequest();
        String agent = http == null ? null : http.getHeader("User-Agent");
        cs.sql("""
                        INSERT INTO legal_acceptance (id, user_id, organisation_id, type, version, accepted_at, ip, user_agent, channel)
                        VALUES (:id, :user, CAST(:org AS uuid), :type, :version, :at, :ip, :ua, :channel)""")
                .param("id", JavaUtils.genId())
                .param("user", userId)
                .param("org", organisationId == null ? null : organisationId.toString())
                .param("type", type.name())
                .param("version", version)
                .param("at", AppTime.now())
                .param("ip", http == null ? null : http.getRemoteAddr())
                .param("ua", agent == null || agent.length() <= 512 ? agent : agent.substring(0, 512))
                .param("channel", channel(http))
                .update();
    }

    /** MOBILE when the request came from the mobile app (it sends X-App-Version), else WEB. */
    static String channel(HttpServletRequest http) {
        if (http == null) return "WEB";
        return http.getHeader("X-App-Version") != null ? "MOBILE" : "WEB";
    }

    private void auditAccepted(UUID organisationId, UUID userId, Map<DocType, String> accepted, boolean forOrganisation) {
        if (organisationId == null) return;
        List<Map<String, String>> list = new ArrayList<>();
        accepted.forEach((t, v) -> list.add(Map.of("type", t.name(), "version", v)));
        audit.record(organisationId, userId, "LEGAL_ACCEPTED", "app_user", userId,
                Map.of("documents", list, "forOrganisation", forOrganisation));
    }

    private static NeedView view(Need n) {
        Doc d = n.doc();
        return new NeedView(d.type().slug(), d.type().title(), d.version(), d.effectiveAt(), d.summary(), n.forOrganisation());
    }

    private static HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs ? attrs.getRequest() : null;
    }
}
