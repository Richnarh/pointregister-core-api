package com.pointregister.apikey.application;

import com.pointregister.apikey.domain.DeveloperShareLink;
import com.pointregister.audit.application.AuditService;
import com.pointregister.config.Auditor;
import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Row;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.RequestContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Share links to the developer docs (spec C4): made, listed and revoked by those who manage keys; opened by anyone
 * with the link, without signing in, until it expires (1 to 30 days) or is revoked. The shared view shows the docs
 * only: no organisation data. Creating and revoking are audited; each open is counted and logged.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class DeveloperShareLinks {
    private static final Logger log = LoggerFactory.getLogger(DeveloperShareLinks.class);

    private final CrudService cs;
    private final AuditService audit;
    private final TransactionTemplate system;
    private final String webUrl;

    public DeveloperShareLinks(CrudService cs, AuditService audit, PlatformTransactionManager tm, @Value("${app.web-url}") String webUrl) {
        this.cs = cs;
        this.audit = audit;
        this.system = new TransactionTemplate(tm);
        this.system.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.webUrl = webUrl.endsWith("/") ? webUrl.substring(0, webUrl.length() - 1) : webUrl;
    }

    public record LinkView(UUID id, String label, DeveloperShareRules.State status, OffsetDateTime expiresAt, OffsetDateTime revokedAt,
                           String revokedBy, OffsetDateTime lastOpenedAt, int openCount, OffsetDateTime createdAt, String createdBy,
                           long version) {
    }

    public record NewLink(String label, Integer expiresInDays) {
    }

    /** A link as created: the only time {@code url} (which holds the token) is shown. */
    public record CreatedLink(LinkView link, String url) {
    }

    /** What the shared view may show of the link itself. */
    public record SharedView(String label, OffsetDateTime expiresAt) {
    }

    // ---- managing

    /** Newest first; revoked and expired ones too, flagged. */
    public List<LinkView> list() {
        return views(DeveloperShareLink.query(cs.getEm()).whereIsNull(DeveloperShareLink._deletedAt)
                .orderByDesc(DeveloperShareLink._createdAt).list());
    }

    /** 400 {@code LABEL_INVALID}, {@code EXPIRY_INVALID}; 403 {@code NOT_IN_SUPPORT_SESSION}; 401 {@code REAUTH_REQUIRED}. */
    @Transactional(noRollbackFor = ApiError.class)
    public CreatedLink create(NewLink in) {
        NewLink body = in == null ? new NewLink(null, null) : in;
        String label = DeveloperShareRules.label(body.label());
        int days = DeveloperShareRules.days(body.expiresInDays());
        RequestContext ctx = requireManager();
        String token = DeveloperShareRules.newToken();
        DeveloperShareLink l = new DeveloperShareLink();
        l.ensureId();
        l.setOrganisationId(ctx.organisationId());
        l.setLabel(label);
        l.setTokenHash(DeveloperShareRules.hash(token));
        l.setExpiresAt(AppTime.now().plusDays(days));
        cs.save(l);
        cs.flush();
        audit.record(ctx.organisationId(), ctx.userId(), "DEV_DOCS_LINK_CREATED", "developer_share_link", l.getId(),
                Map.of("label", label, "expiresAt", l.getExpiresAt().toString()));
        return new CreatedLink(views(List.of(l)).getFirst(), webUrl + "/developers/shared/" + token);
    }

    /** 404 {@code NOT_FOUND}; 400 {@code VERSION_REQUIRED}; 409 {@code VERSION_CONFLICT}. A link revoked already is returned as it is. */
    @Transactional(noRollbackFor = ApiError.class)
    public LinkView revoke(UUID id, Long version) {
        DeveloperShareLink l = find(id);
        RequestContext ctx = requireManager();
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (version != l.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This link was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        if (l.getRevokedAt() != null) return views(List.of(l)).getFirst();
        l.setRevokedAt(AppTime.now());
        l.setRevokedBy(Auditor.current());
        cs.save(l);
        cs.flush();
        audit.record(ctx.organisationId(), ctx.userId(), "DEV_DOCS_LINK_REVOKED", "developer_share_link", l.getId(), Map.of("label", l.getLabel()));
        return views(List.of(l)).getFirst();
    }

    // ---- the shared view (no sign-in)

    private record Found(UUID id, UUID organisationId, OffsetDateTime expiresAt, OffsetDateTime revokedAt) {
    }

    /**
     * {@code GET /developer/shared/{token}}: the link's label and expiry, counted as an open. 404 {@code NOT_FOUND} for
     * a token that is not a link; 410 {@code SHARE_LINK_EXPIRED} for one expired or revoked.
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public SharedView open(String token, String ip) {
        Found f = requireLive(token);
        return SystemContext.run(() -> system.execute(s -> {
            TenantSession.bind(cs.getEm(), f.organisationId(), null);
            String label = cs.sql("""
                            UPDATE developer_share_link SET last_opened_at = now(), open_count = open_count + 1
                            WHERE id = :id RETURNING label""")
                    .param("id", f.id()).scalar(String.class);
            log.info("Developer docs share link opened: link {} of organisation {} from {}", f.id(), f.organisationId(), ip);
            return new SharedView(label, f.expiresAt());
        }));
    }

    /** The checks of {@link #open} without counting an open (the contract the shared view loads). */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void requireLiveLink(String token) {
        requireLive(token);
    }

    private Found requireLive(String token) {
        if (!DeveloperShareRules.looksLikeToken(token)) throw notFound();
        Found f = SystemContext.run(() -> system.execute(s -> cs.sql(
                        "SELECT id, organisation_id, expires_at, revoked_at FROM developer_share_link_lookup(:hash)")
                .param("hash", DeveloperShareRules.hash(token))
                .list(r -> new Found((UUID) r.get(0), (UUID) r.get(1), r.getOffsetDateTime("expires_at"), r.getOffsetDateTime("revoked_at")))
                .stream().findFirst().orElse(null)));
        if (f == null) throw notFound();
        if (DeveloperShareRules.state(f.expiresAt(), f.revokedAt(), AppTime.now()) != DeveloperShareRules.State.ACTIVE) {
            throw new ApiError(HttpStatus.GONE, "This link has expired.", "SHARE_LINK_EXPIRED");
        }
        return f;
    }

    // ---- helpers

    private DeveloperShareLink find(UUID id) {
        DeveloperShareLink l = cs.findById(DeveloperShareLink.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (l == null) throw new ApiError(HttpStatus.NOT_FOUND, "Share link not found", "NOT_FOUND");
        return l;
    }

    private List<LinkView> views(List<DeveloperShareLink> links) {
        OffsetDateTime now = AppTime.now();
        // opens are written by native SQL: read them fresh, never from the persistence context
        Map<UUID, Row> opens = new HashMap<>();
        if (!links.isEmpty()) {
            cs.sql("SELECT id, last_opened_at, open_count FROM developer_share_link WHERE id IN (:ids)")
                    .param("ids", links.stream().map(DeveloperShareLink::getId).toList())
                    .list(r -> r).forEach((Row r) -> opens.put((UUID) r.get("id"), r));
        }
        return links.stream().map(l -> {
            Row o = opens.get(l.getId());
            return new LinkView(l.getId(), l.getLabel(), DeveloperShareRules.state(l.getExpiresAt(), l.getRevokedAt(), now), l.getExpiresAt(),
                    l.getRevokedAt(), l.getRevokedBy(), o == null ? null : o.getOffsetDateTime("last_opened_at"),
                    o == null ? 0 : o.intValue("open_count"), l.getCreatedAt(), l.getCreatedBy(), l.getVersion());
        }).toList();
    }

    /** Links are made and revoked by people only: never in a support session, always after a recent sign-in. */
    private static RequestContext requireManager() {
        RequestContext ctx = RequestContext.current();
        if (ctx.isSupport()) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Share links are not changed in a support session.", "NOT_IN_SUPPORT_SESSION");
        }
        return RequestContext.requireRecentAuth();
    }

    private static ApiError notFound() {
        return new ApiError(HttpStatus.NOT_FOUND, "Not found", "NOT_FOUND");
    }
}
