package com.pointregister.config;

import com.pointregister.access.application.MembershipGuard;
import com.pointregister.access.application.PermissionCatalog;
import com.pointregister.apikey.application.ApiKeyAuthenticator;
import com.pointregister.apikey.application.ApiKeyMeter;
import com.pointregister.apikey.application.ApiKeySecrets;
import com.pointregister.apikey.application.ApiScopes;
import com.pointregister.config.logging.LogContext;
import com.pointregister.identity.application.JwtService;
import com.pointregister.utils.ApiResponse;
import com.pointregister.utils.RequestContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Authenticates requests from the access token. The organisation, membership and role come only from the token,
 * never from the URL or the body. The security principal is the user id; the {@link RequestContext} travels in the
 * authentication details, with a {@code ROLE_*} authority and one authority per permission.
 * <p>
 * After the token checks out, {@link MembershipGuard} confirms the membership is still active, its role unchanged
 * and the organisation not suspended.
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    private final JwtService jwtService;
    private final RouteConfig routeConfig;
    private final MembershipGuard membershipGuard;
    private final PermissionCatalog permissions;
    private final ApiKeyAuthenticator apiKeys;
    private final ApiKeyMeter meter;
    private final com.pointregister.privacy.application.LegalAcceptances legal;
    private final com.pointregister.privacy.application.LegalDocuments legalDocuments;
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(JwtAuthenticationFilter.class);
    private final JsonMapper json = JsonMapper.builder().findAndAddModules().build();

    private final AntPathMatcher pathMatcher = new AntPathMatcher();

    /**
     * What a support session never reaches: anything about a person (it has none), sign-in, support grants
     * themselves, invitations (they need an inviting member), and ownership and security settings.
     */
    static boolean supportBlocked(String method, String path) {
        return path.equals("/me") || path.startsWith("/me/") || path.startsWith("/auth/") || path.startsWith("/support-grants")
                || path.startsWith("/invitations") || path.startsWith("/organisation/transfer-ownership")
                || path.startsWith("/organisation/security-policy") || path.startsWith("/platform")
                || path.equals("/setup") || path.startsWith("/setup/");
    }

    /** All an enrol-only token may do: see and set up two-factor authentication. */
    static final java.util.Set<String> ENROL_ONLY_ROUTES = java.util.Set.of(
            "GET /me/mfa", "POST /me/mfa/totp/setup", "POST /me/mfa/totp/confirm");

    public JwtAuthenticationFilter(JwtService jwtService, RouteConfig routeConfig, MembershipGuard membershipGuard,
                                   PermissionCatalog permissions, ApiKeyAuthenticator apiKeys, ApiKeyMeter meter,
                                   com.pointregister.privacy.application.LegalAcceptances legal,
                                   com.pointregister.privacy.application.LegalDocuments legalDocuments) {
        this.legal = legal;
        this.legalDocuments = legalDocuments;
        this.jwtService = jwtService;
        this.routeConfig = routeConfig;
        this.membershipGuard = membershipGuard;
        this.permissions = permissions;
        this.apiKeys = apiKeys;
        this.meter = meter;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        // the decoded path within the application: the public list and the support and enrol-only checks all see the
        // same path (so %6De cannot pass for /me). Dot segments, semicolons and encoded slashes never get here: the
        // security firewall refuses them with 400 (SecurityRoutesTest)
        String routed = new org.springframework.web.util.UrlPathHelper().getPathWithinApplication(request);
        String token = extractToken(request);

        // the developer contract is built from springdoc's document, which production serves only inside the API
        if (routed.equals("/internal") || routed.startsWith("/internal/")) {
            write(response, HttpStatus.NOT_FOUND, "Not found", "NOT_FOUND");
            return;
        }

        if (isPublic(request.getMethod(), routed)) {
            // Public routes always run in the system context, even when a token is sent: sign-up, sign-in and
            // refresh bind the organisation they act on themselves.
            filterChain.doFilter(request, response);
            return;
        }

        if (token == null) {
            write(response, HttpStatus.UNAUTHORIZED, "Sign in to continue.", "UNAUTHENTICATED");
            return;
        }

        if (ApiKeySecrets.isKey(token)) {
            withApiKey(request, response, filterChain, token, routed);
            return;
        }

        RequestContext ctx;
        try {
            ctx = toContext(jwtService.parse(token));
        } catch (Exception e) {
            write(response, HttpStatus.UNAUTHORIZED, "Invalid or expired token", "TOKEN_INVALID");
            return;
        }

        if (ctx.isSupport() && supportBlocked(request.getMethod(), routed)) {
            write(response, HttpStatus.FORBIDDEN, "Not available in a support session.", "NOT_IN_SUPPORT_SESSION");
            return;
        }
        if (ctx.enrolOnly() && !ENROL_ONLY_ROUTES.contains(request.getMethod().toUpperCase() + " " + routed)) {
            write(response, HttpStatus.FORBIDDEN, "Set up two-factor authentication to continue.", MembershipGuard.MFA_ENROLMENT_REQUIRED);
            return;
        }
        authenticate(ctx);
        // every later log line of this request carries orgId and userId (cleared by RequestLogFilter)
        LogContext.bind(ctx);
        String denial = membershipGuard.denialFor(ctx);
        if (denial != null) {
            SecurityContextHolder.clearContext();
            // PERMISSIONS_CHANGED: the web app refreshes silently and retries; MFA_ENROLMENT_REQUIRED: it signs in
            // again and gets an enrol-only token; the others sign the person out
            HttpStatus status = MembershipGuard.PERMISSIONS_CHANGED.equals(denial) || MembershipGuard.MFA_REQUIRED.equals(denial)
                    || MembershipGuard.SESSION_ENDED.equals(denial)
                    || MembershipGuard.MFA_ENROLMENT_REQUIRED.equals(denial) ? HttpStatus.UNAUTHORIZED : HttpStatus.FORBIDDEN;
            write(response, status, switch (denial) {
                case MembershipGuard.ORGANISATION_SUSPENDED -> "This organisation is suspended.";
                case MembershipGuard.PERMISSIONS_CHANGED -> "Your permissions changed. Refreshing your session.";
                case MembershipGuard.MFA_ENROLMENT_REQUIRED -> "Your organisation requires two-factor authentication. Sign in again to set it up.";
                case MembershipGuard.MFA_REQUIRED -> "Your organisation requires two-factor authentication. Sign in again with your code.";
                case MembershipGuard.SESSION_ENDED -> "Your session has ended. Sign in again.";
                case MembershipGuard.SUPPORT_ENDED -> "The support grant has ended.";
                default -> "You no longer have access to this organisation.";
            }, denial);
            return;
        }
        // a material change to the terms or the privacy policy is in effect and not accepted yet: nothing but accepting
        // it (and signing out). Support sessions have no person to accept; API keys work on the owner's acceptance
        if (!ctx.isSupport() && !ctx.enrolOnly() && !legalExempt(routed) && legalDocuments.anyRequired()) {
            var needs = legal.outstanding(ctx);
            if (!needs.isEmpty()) {
                SecurityContextHolder.clearContext();
                writeWithData(response, HttpStatus.UNAVAILABLE_FOR_LEGAL_REASONS, "Accept the updated terms to continue.",
                        LEGAL_ACCEPTANCE_REQUIRED, java.util.Map.of("required", needs.stream().map(n -> java.util.Map.of(
                                "type", n.doc().type().slug(), "version", n.doc().version(), "forOrganisation", n.forOrganisation())).toList()));
                return;
            }
        }
        filterChain.doFilter(request, response);
    }

    public static final String LEGAL_ACCEPTANCE_REQUIRED = "LEGAL_ACCEPTANCE_REQUIRED";

    /** What a person with a legal document to accept may still reach: what to accept, and accepting it. */
    static boolean legalExempt(String path) {
        return path.equals("/me/legal") || path.startsWith("/me/legal/");
    }

    /**
     * A request with an API key: the key's service member, after the same membership checks as a person (active, the
     * organisation not suspended). Then the key's rate limit (429 {@code RATE_LIMITED}, {@code X-RateLimit-*} on every
     * response), then its scopes ({@link ApiScopes}: 403 {@code KEY_ROUTE_BLOCKED} or {@code KEY_SCOPE_MISSING}). Every
     * request past the membership checks is logged for the key, refusals included.
     */
    private void withApiKey(HttpServletRequest request, HttpServletResponse response, FilterChain chain, String key,
                            String routed) throws IOException, ServletException {
        ApiKeyAuthenticator.Outcome outcome = apiKeys.authenticate(key, request.getRemoteAddr());
        if (outcome.refused()) {
            write(response, outcome.status(), outcome.message(), outcome.code());
            return;
        }
        RequestContext ctx = outcome.context();
        authenticate(ctx);
        LogContext.bind(ctx);
        String denial = membershipGuard.denialFor(ctx);
        if (denial != null) {
            SecurityContextHolder.clearContext();
            if (MembershipGuard.ORGANISATION_SUSPENDED.equals(denial)) {
                write(response, HttpStatus.FORBIDDEN, "This organisation is suspended.", denial);
            } else {
                write(response, HttpStatus.UNAUTHORIZED, "This API key was revoked.", ApiKeyAuthenticator.KEY_REVOKED);
            }
            return;
        }
        Instant at = Instant.now();
        long started = System.nanoTime();
        boolean failed = false;
        boolean quiet = false;
        try {
            int used = meter.count(ctx, at);
            int limit = outcome.rateLimit();
            long reset = at.truncatedTo(ChronoUnit.MINUTES).plus(1, ChronoUnit.MINUTES).getEpochSecond();
            response.setHeader("X-RateLimit-Limit", String.valueOf(limit));
            response.setHeader("X-RateLimit-Remaining", String.valueOf(Math.max(0, limit - used)));
            response.setHeader("X-RateLimit-Reset", String.valueOf(reset));
            if (used > limit) {
                // only the minute's first refusal is logged: a looping client must not write a row per refused request
                quiet = used > limit + 1;
                response.setHeader("Retry-After", String.valueOf(Math.max(1, reset - at.getEpochSecond())));
                write(response, HttpStatus.TOO_MANY_REQUESTS, "Too many requests with this API key. Try again shortly.", "RATE_LIMITED");
                return;
            }
            ApiScopes.Need need = ApiScopes.need(request.getMethod(), routed);
            if (need.blocked()) {
                write(response, HttpStatus.FORBIDDEN, "API keys can't use this route.", ApiScopes.ROUTE_BLOCKED);
                return;
            }
            String missing = need.missing(ctx.apiKey().scopes());
            if (missing != null) {
                writeWithData(response, HttpStatus.FORBIDDEN, "This API key has no " + missing + " scope.", "KEY_SCOPE_MISSING",
                        java.util.Map.of("scope", missing));
                return;
            }
            chain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException e) {
            failed = true;
            throw e;
        } finally {
            Object route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            if (!quiet) try {
                meter.log(ctx, at, new ApiKeyMeter.Logged(request.getMethod(), route == null ? null : route.toString(), routed,
                        failed ? 500 : response.getStatus(), (System.nanoTime() - started) / 1_000_000, request.getRemoteAddr(),
                        (String) request.getAttribute(RequestIdFilter.ATTRIBUTE)));
            } catch (RuntimeException e) {
                // the log never fails the request it describes
                log.warn("API key request not logged: {}", e.toString());
            }
        }
    }

    private static RequestContext toContext(JwtService.AccessClaims claims) {
        return new RequestContext(claims.userId(), claims.organisationId(), claims.membershipId(), claims.role(),
                claims.amr(), claims.authTime(), claims.enrolOnly(), claims.issuedAt(), claims.support(), claims.sessionId());
    }

    private void authenticate(RequestContext ctx) {
        List<GrantedAuthority> authorities = new ArrayList<>();
        authorities.add(new SimpleGrantedAuthority("ROLE_" + ctx.role()));
        permissions.permissionsOf(ctx.role()).forEach(p -> authorities.add(new SimpleGrantedAuthority(p)));
        UsernamePasswordAuthenticationToken auth = new UsernamePasswordAuthenticationToken(ctx.userId().toString(), null, authorities);
        auth.setDetails(ctx);
        SecurityContextHolder.getContext().setAuthentication(auth);
    }

    private static String extractToken(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header != null && header.startsWith("Bearer ")) {
            String token = header.substring(7).trim();
            return token.isEmpty() ? null : token;
        }
        return null;
    }

    public boolean isPublic(String method, String path) {
        for (String pattern : routeConfig.getSimple()) {
            if (pathMatcher.match(pattern, path)) return true;
        }
        for (String regex : routeConfig.getRegex()) {
            if (Pattern.matches(regex, path)) return true;
        }
        if (routeConfig.getMethods() != null) {
            List<String> patterns = routeConfig.getMethods().get(method.toUpperCase());
            if (patterns != null) {
                for (String pattern : patterns) {
                    if (pathMatcher.match(pattern, path)) return true;
                }
            }
        }
        return false;
    }

    private void writeWithData(HttpServletResponse response, HttpStatus status, String message, String code, Object data) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(json.writeValueAsString(ApiResponse.error(message, status, data, code)));
    }

    private void write(HttpServletResponse response, HttpStatus status, String message, String code) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(json.writeValueAsString(ApiResponse.error(message, status, code)));
    }
}
