package com.pointregister.utils;

import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Who is calling and in which organisation, taken only from the verified access token (never from headers, paths
 * or bodies). This is the tenant context: {@link com.pointregister.config.TenantTransactionManager} writes it into
 * every transaction for row-level security, and {@link com.pointregister.config.OrganisationTenancy} uses it for
 * the Hibernate tenant filter.
 *
 * @param userId         the signed-in person (token {@code sub})
 * @param organisationId the active organisation (token {@code org})
 * @param membershipId   the person's membership in that organisation (token {@code mbr})
 * @param role           role code in the organisation, e.g. {@code OWNER}
 * @param amr            sign-in methods behind this session (e.g. {@code ["pwd"]})
 * @param authTime       when the person last proved who they are (step-up checks)
 * @param enrolOnly      the token may only set up two-factor authentication: the organisation requires it and the
 *                       person has none yet
 * @param issuedAt       when the access token was issued (tokens from before a password reset are refused)
 * @param support        set for a support session (a platform admin under a support grant), else null
 * @param sessionId      the sign-in session (refresh-token family) the token belongs to (token {@code sid}); null for
 *                       tokens without one (support, enrol-only, or issued before sessions were named)
 * @param apiKey         set when the request came with an API key: the key's service member is then the user and
 *                       membership, and {@code authTime} is null (a key never passes a recent sign-in check)
 */
public record RequestContext(UUID userId, UUID organisationId, UUID membershipId, String role,
                             List<String> amr, Instant authTime, boolean enrolOnly, Instant issuedAt, Support support,
                             UUID sessionId, ApiKey apiKey) {

    /** A person's context (no API key). */
    public RequestContext(UUID userId, UUID organisationId, UUID membershipId, String role, List<String> amr, Instant authTime,
                          boolean enrolOnly, Instant issuedAt, Support support, UUID sessionId) {
        this(userId, organisationId, membershipId, role, amr, authTime, enrolOnly, issuedAt, support, sessionId, null);
    }

    /** A context without a named session. */
    public RequestContext(UUID userId, UUID organisationId, UUID membershipId, String role, List<String> amr, Instant authTime,
                          boolean enrolOnly, Instant issuedAt, Support support) {
        this(userId, organisationId, membershipId, role, amr, authTime, enrolOnly, issuedAt, support, null, null);
    }

    /**
     * A platform admin working in the organisation through a support grant: {@code userId} is then the admin's id
     * (never an app user), {@code membershipId} is null, and the role is {@code SUPPORT_READ} or {@code SUPPORT_WRITE}.
     */
    public record Support(UUID grantId, UUID adminId, String adminEmail, boolean write) {
    }

    public boolean isSupport() {
        return support != null;
    }

    /** The API key a request came with: its id, its prefix (named in the audit log) and its scopes. */
    public record ApiKey(UUID id, String prefix, List<String> scopes) {
        public ApiKey {
            scopes = scopes == null ? List.of() : List.copyOf(scopes);
        }
    }

    public boolean isApiKey() {
        return apiKey != null;
    }

    public RequestContext {
        amr = amr == null ? List.of() : List.copyOf(amr);
    }

    /** The current request's context, if it is authenticated with an access token. */
    public static Optional<RequestContext> find() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || auth instanceof AnonymousAuthenticationToken) return Optional.empty();
        return auth.getDetails() instanceof RequestContext rc ? Optional.of(rc) : Optional.empty();
    }

    /** Sensitive actions need a sign-in this recent; otherwise the person signs in again. */
    public static final java.time.Duration RECENT_AUTH = java.time.Duration.ofMinutes(10);

    /** 401 {@code REAUTH_REQUIRED} unless the current session proved who it is within {@link #RECENT_AUTH}. */
    public static RequestContext requireRecentAuth() {
        RequestContext ctx = current();
        if (ctx.authTime() == null || ctx.authTime().isBefore(AppTime.now().toInstant().minus(RECENT_AUTH))) {
            throw new ApiError(HttpStatus.UNAUTHORIZED, "Sign in again to confirm it's you.", "REAUTH_REQUIRED");
        }
        return ctx;
    }

    /** The current request's context; 401 when the request is not authenticated. */
    public static RequestContext current() {
        return find().orElseThrow(() -> new ApiError(HttpStatus.UNAUTHORIZED, "Not authenticated", "UNAUTHENTICATED"));
    }
}
