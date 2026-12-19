package com.pointregister;

import com.pointregister.config.JwtAuthenticationFilter;
import com.pointregister.config.RouteConfig;
import com.pointregister.identity.application.JwtService;
import com.pointregister.notification.Mailer;
import com.pointregister.support.ApiClient;
import com.pointregister.support.ApiClient.Response;
import com.pointregister.support.TestDatabases;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockReset;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;

/**
 * Every endpoint that is not on the public list answers 401 without a token and with an invalid, expired, foreign,
 * unsigned, confused-algorithm or platform token (carry-over item 17); the public list opens only approved routes;
 * the platform console answers 401 to organisation tokens; paths that try to pass for a public route are refused.
 * Plus the password reset flow and the real sign-in, sign-up and reset rate limits.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SecurityRoutesTest {
    private static final String PASSWORD = "correct horse battery";

    /** The API's signing key in this test, so tokens can be signed as the API would, with one thing changed. */
    static final java.security.KeyPair OUR_KEY;

    static {
        try {
            OUR_KEY = rsa();
        } catch (java.security.GeneralSecurityException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) {
        registry.add("auth.jwt.private-key", () -> "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(OUR_KEY.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----");
        String url = TestDatabases.create("asset_security_routes");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> TestDatabases.APP_USER);
        registry.add("spring.datasource.password", () -> TestDatabases.APP_PASSWORD);
        registry.add("spring.flyway.user", () -> TestDatabases.OWNER_USER);
        registry.add("spring.flyway.password", () -> TestDatabases.OWNER_PASSWORD);
        registry.add("auth.refresh-cookie.secure", () -> "false");
        // the real limits
        registry.add("auth.rate-limits.signin-per-minute", () -> "5");
        registry.add("auth.rate-limits.signup-per-hour", () -> "3");
        registry.add("auth.rate-limits.password-reset-per-hour", () -> "10");
    }

    @LocalServerPort
    int port;

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    @Autowired
    JwtAuthenticationFilter jwtFilter;

    @Autowired
    RouteConfig routes;

    @Autowired
    JwtService jwt;

    @Value("${auth.jwt.key-id}")
    String keyId;

    /**
     * Every route that may be called without an access token. Adding one is a security decision: add it here in the
     * same change, with the reason in application.yml.
     */
    static final Set<String> APPROVED_PUBLIC = Set.of(
            "/auth/signup", "/auth/login", "/auth/refresh", "/auth/logout", "/auth/google", "/auth/apple",
            "/auth/link/confirm", "/auth/mfa/verify", "/auth/mfa/send", "/auth/oauth/nonce",
            "/auth/password/forgot", "/auth/password/reset",
            "/invitations/accept", "/invitations/preview",
            // its own tokens, checked by PlatformGuard (thePlatformConsoleRefusesOrganisationTokens)
            "/platform/**",
            "/storage/local/object",
            "/reference/regions", "/sectors", "/sectors/*",
            // a fault reported from an asset's QR code (off unless the organisation turns it on; the token is checked)
            "/public/faults/*", "/public/faults/*/photos",
            // a tenant reporting a fault on their unit from their lease's link (the token is checked; the pack's feature too)
            "/public/tenant/*", "/public/tenant/*/faults",
            // the check of a transfer certificate's code (the number, date, both names and the count only)
            "/public/verify/transfer/*",
            // delivery reports of the SMS and email providers, signed with X-Signature (HMAC-SHA256)
            "/webhooks/sms/*", "/webhooks/email/*",
            // Paystack's events (the HMAC-SHA512 signature is the permission)
            "/billing/paystack/webhook",
            // the public price list, and the landing page's wording (global, no organisation data)
            "/prices", "/sector-features", "/landing-texts",
            // the landing page's Enterprise enquiry form (rate limited per address, a honeypot and a minimum time)
            "/enquiries",
            // the developer docs through a share link (the token is checked; the docs only, no organisation data)
            "/developer/shared/*", "/developer/shared/*/openapi.json",
            // the legal documents (terms, privacy, cookies, dpa), every published version and its PDF
            "/legal/**",
            "/actuator/health", "/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html");
    /**
     * Every controller route the filter lets through without an access token, as "METHOD pattern". A wildcard entry
     * opens every method under it, so a new route under one (a DELETE beside a public GET, another /platform/auth/
     * step) fails here until it is approved. /platform routes outside /platform/auth/ are left out: PlatformGuard asks
     * for a platform token there (thePlatformConsoleRefusesOrganisationTokens).
     */
    static final Set<String> APPROVED_PUBLIC_ROUTES = Set.of(
            "POST /auth/signup", "POST /auth/login", "POST /auth/refresh", "POST /auth/logout", "POST /auth/google",
            "POST /auth/apple", "POST /auth/link/confirm", "POST /auth/mfa/verify", "POST /auth/mfa/send",
            "POST /auth/oauth/nonce", "POST /auth/password/forgot", "POST /auth/password/reset",
            "POST /invitations/accept", "POST /invitations/preview",
            "POST /platform/auth/login", "POST /platform/auth/mfa/verify",
            "PUT /storage/local/object", "GET /storage/local/object",
            "GET /reference/regions", "GET /sectors", "GET /sectors/{code}",
            "GET /public/faults/{token}", "POST /public/faults/{token}", "POST /public/faults/{token}/photos",
            "GET /public/verify/transfer/{publicCode}", "POST /webhooks/{channel}/{provider}",
            "GET /public/tenant/{token}", "POST /public/tenant/{token}/faults",
            "POST /billing/paystack/webhook", "GET /prices", "GET /sector-features", "GET /landing-texts",
            "POST /enquiries",
            "GET /developer/shared/{token}", "GET /developer/shared/{token}/openapi.json",
            "GET /legal/{type}", "GET /legal/{type}/versions", "GET /legal/{type}/versions/{version}",
            "GET /legal/{type}/versions/{version}/pdf");
    /** Served outside the controllers (actuator, springdoc). */
    static final Set<String> NOT_CONTROLLERS = Set.of("/actuator/health", "/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html");

    @MockitoBean(reset = MockReset.NONE)
    Mailer mailer;

    ApiClient api;

    @BeforeAll
    void client() {
        api = new ApiClient(port);
    }

    @Test
    @Order(1)
    void everyNonPublicRouteNeedsAToken() {
        Map<String, String> badTokens = badTokens();
        List<String> checked = new ArrayList<>();
        mappings.getHandlerMethods().forEach((info, method) -> {
            if (info.getPathPatternsCondition() == null) return;
            Set<RequestMethod> verbs = info.getMethodsCondition().getMethods();
            for (String pattern : info.getPathPatternsCondition().getPatternValues()) {
                if (pattern.startsWith("/error") || pattern.startsWith("/v3/api-docs") || pattern.startsWith("/swagger-ui")) continue;
                String path = pattern.replaceAll("\\{[^}]+}", UUID.randomUUID().toString());
                for (RequestMethod verb : verbs.isEmpty() ? Set.of(RequestMethod.GET) : verbs) {
                    if (jwtFilter.isPublic(verb.name(), path)) continue;
                    Object body = verb == RequestMethod.GET ? null : Map.of();
                    Response none = api.send(verb.name(), path, null, body, null);
                    assertThat(none.status()).as(verb + " " + path + " without a token").isEqualTo(401);
                    for (Map.Entry<String, String> bad : badTokens.entrySet()) {
                        Response refused = api.send(verb.name(), path, bad.getValue(), body, null);
                        assertThat(refused.status()).as(verb + " " + path + " with " + bad.getKey()).isEqualTo(401);
                        assertThat(refused.error()).as(verb + " " + path + " with " + bad.getKey()).isEqualTo("TOKEN_INVALID");
                    }
                    checked.add(verb + " " + path);
                }
            }
        });
        assertThat(checked).hasSizeGreaterThan(30);
    }

    @Test
    @Order(2)
    void forgottenPasswordsAreReset() {
        Response signup = api.post("/auth/signup", null, Map.of("organisationName", "Reset Co", "regionCode", "GA",
                "email", "reset@example.test", "password", PASSWORD));
        String refresh = signup.refreshCookie().orElseThrow();
        String access = signup.data().path("accessToken").asString();

        // the same answer for an email without an account
        assertThat(api.post("/auth/password/forgot", null, Map.of("email", "nobody@example.test")).status()).isEqualTo(200);
        assertThat(api.post("/auth/password/forgot", null, Map.of("email", "reset@example.test")).status()).isEqualTo(200);
        ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> link = ArgumentCaptor.forClass(String.class);
        verify(mailer, atLeastOnce()).sendPasswordReset(eq("reset@example.test"), any(), code.capture(), link.capture());

        assertThat(api.post("/auth/password/reset", null, Map.of("email", "reset@example.test", "code", "000000",
                "password", "a new long passphrase")).error()).isEqualTo("CODE_INVALID");
        assertThat(api.post("/auth/password/reset", null, Map.of("email", "reset@example.test", "code", code.getValue(),
                "password", "Password2026!")).error()).isEqualTo("PASSWORD_TOO_COMMON");
        assertThat(api.post("/auth/password/reset", null, Map.of("email", "reset@example.test", "code", code.getValue(),
                "password", "a new long passphrase")).status()).isEqualTo(200);

        // every session ended, access tokens included; the old password no longer works, the new one does; the link is used up
        assertThat(api.refresh(refresh).status()).isEqualTo(401);
        Response ended = api.get("/me", access);
        assertThat(ended.status()).isEqualTo(401);
        assertThat(ended.error()).isEqualTo("SESSION_ENDED");
        assertThat(api.post("/auth/login", null, Map.of("email", "reset@example.test", "password", PASSWORD)).status()).isEqualTo(401);
        Response fresh = api.post("/auth/login", null, Map.of("email", "reset@example.test", "password", "a new long passphrase"));
        assertThat(fresh.status()).isEqualTo(200);
        assertThat(api.get("/me", fresh.data().path("accessToken").asString()).status()).isEqualTo(200);
        assertThat(api.post("/auth/password/reset", null, Map.of("token", link.getValue(), "password", "yet another passphrase")).error())
                .isEqualTo("CODE_INVALID");
    }

    @Test
    @Order(2)
    void anUnknownRefreshCookieIs401Not500() {
        // reported by the owner UI: a stale cookie after an API restart answered 500
        for (int i = 0; i < 2; i++) {
            Response stale = api.refresh("0000000000000000000000000000000000000000000000000000000000000000");
            assertThat(stale.status()).isEqualTo(401);
            assertThat(stale.error()).isEqualTo("REFRESH_INVALID");
        }
        assertThat(api.send("POST", "/auth/refresh", null, null, null).error()).isEqualTo("REFRESH_MISSING");
    }

    @Test
    @Order(3)
    void signInIsLimitedPerAddressAndEmail() {
        for (int i = 0; i < 5; i++) {
            api.post("/auth/login", null, Map.of("email", "limit@example.test", "password", "wrong password!"));
        }
        Response limited = api.post("/auth/login", null, Map.of("email", "limit@example.test", "password", "wrong password!"));
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.raw().headers().firstValue("Retry-After")).isPresent();
        // another email from the same address is not affected
        assertThat(api.post("/auth/login", null, Map.of("email", "other@example.test", "password", "wrong password!")).status())
                .isEqualTo(401);
    }

    @Test
    @Order(4)
    void signUpIsLimitedPerAddress() {
        // order 2 used one of the three sign-ups this hour
        for (int i = 0; i < 2; i++) {
            assertThat(api.post("/auth/signup", null, Map.of("organisationName", "Org " + i, "regionCode", "GA",
                    "email", "many" + i + "@example.test", "password", PASSWORD)).status()).isEqualTo(201);
        }
        Response limited = api.post("/auth/signup", null, Map.of("organisationName", "One too many", "regionCode", "GA",
                "email", "many9@example.test", "password", PASSWORD));
        assertThat(limited.status()).isEqualTo(429);
    }

    // ---- carry-over item 17

    /** Access-token claims for someone who does not exist; only the signature, expiry or type is ever wrong. */
    private static Map<String, Object> claims() {
        return Map.of("org", UUID.randomUUID().toString(), "mbr", UUID.randomUUID().toString(), "role", "OWNER",
                "amr", List.of("pwd"), "auth_time", java.time.Instant.now().getEpochSecond(),
                "iat_ms", System.currentTimeMillis());
    }

    /** Tokens the filter must refuse as TOKEN_INVALID, each wrong in one way only. */
    private Map<String, String> badTokens() {
        String subject = UUID.randomUUID().toString();
        Map<String, String> tokens = new LinkedHashMap<>();
        tokens.put("garbage", "not.a.token");
        tokens.put("an expired token", jwt.issueStep(JwtService.TYPE_ACCESS, subject, claims(), java.time.Duration.ofMinutes(-2)));
        // a platform console token (same key, typ "platform") carrying every access claim: only its type is wrong
        tokens.put("a platform token", jwt.issueStep("platform", subject, claims(), java.time.Duration.ofMinutes(5)));
        tokens.put("another key", token(subject, keyId, JwtService.ISSUER, Signing.OTHER_RSA));
        tokens.put("an unknown key id", token(subject, "unknown-" + keyId, JwtService.ISSUER, Signing.OURS));
        tokens.put("another issuer", token(subject, keyId, "https://accounts.google.com", Signing.OURS));
        tokens.put("no signature (alg none)", token(subject, keyId, JwtService.ISSUER, Signing.NONE));
        tokens.put("HS256 keyed with our public key", token(subject, keyId, JwtService.ISSUER, Signing.HS256_PUBLIC_KEY));
        return tokens;
    }

    private enum Signing { OURS, OTHER_RSA, NONE, HS256_PUBLIC_KEY }

    /** An access token with our claims and the given key id, issuer and signing. */
    private static String token(String subject, String kid, String issuer, Signing signing) {
        var builder = io.jsonwebtoken.Jwts.builder().header().keyId(kid).and()
                .issuer(issuer).subject(subject)
                .claims(claims()).claim("typ", JwtService.TYPE_ACCESS)
                .id(UUID.randomUUID().toString()).issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 300_000));
        try {
            return switch (signing) {
                case OURS -> builder.signWith(OUR_KEY.getPrivate(), io.jsonwebtoken.Jwts.SIG.RS256).compact();
                case OTHER_RSA -> builder.signWith(rsa().getPrivate(), io.jsonwebtoken.Jwts.SIG.RS256).compact();
                case NONE -> builder.compact();
                // algorithm confusion: the verifier's RSA public key used as an HMAC secret
                case HS256_PUBLIC_KEY -> builder.signWith(io.jsonwebtoken.security.Keys.hmacShaKeyFor(OUR_KEY.getPublic().getEncoded()),
                        io.jsonwebtoken.Jwts.SIG.HS256).compact();
            };
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static java.security.KeyPair rsa() throws java.security.GeneralSecurityException {
        var generator = java.security.KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    @Test
    @Order(1)
    void theBadTokensAreWrongOnlyWhereTheySay() {
        // the same claims, signed by our key under our key id and issuer, in date, get past the token check (and are
        // then refused for the membership that does not exist): each TOKEN_INVALID above is for the one thing changed
        for (String good : List.of(token(UUID.randomUUID().toString(), keyId, JwtService.ISSUER, Signing.OURS),
                jwt.issueStep(JwtService.TYPE_ACCESS, UUID.randomUUID().toString(), claims(), java.time.Duration.ofMinutes(5)))) {
            Response me = api.get("/me", good);
            assertThat(me.error()).isNotEqualTo("TOKEN_INVALID");
            assertThat(me.status()).isIn(401, 403);
        }
    }

    @Test
    @Order(1)
    void thePublicListHoldsOnlyApprovedRealRoutes() {
        assertThat(routes.getRegex()).as("public regex routes").isEmpty();
        assertThat(routes.getMethods() == null ? Map.of() : routes.getMethods()).as("public routes by method").isEmpty();
        assertThat(routes.getSimple()).as("public routes not approved in SecurityRoutesTest.APPROVED_PUBLIC").isSubsetOf(APPROVED_PUBLIC);

        // every entry matches a mapped route, so a stale entry cannot open a route added later under its name
        org.springframework.util.AntPathMatcher matcher = new org.springframework.util.AntPathMatcher();
        List<String> mapped = new ArrayList<>();
        List<String> mappedPatterns = new ArrayList<>();
        mappings.getHandlerMethods().keySet().forEach(info -> {
            if (info.getPathPatternsCondition() != null) {
                info.getPathPatternsCondition().getPatternValues().forEach(p -> {
                    mapped.add(p.replaceAll("\\{[^}]+}", "x"));
                    mappedPatterns.add(p.replaceAll("\\{[^}]+}", "*"));
                });
            }
        });
        for (String entry : routes.getSimple()) {
            if (NOT_CONTROLLERS.contains(entry)) continue;
            // the entry covers a route (/public/faults/* over /public/faults/{token}), or names some of a route's
            // values (/webhooks/sms/* inside /webhooks/{channel}/{provider})
            String sample = entry.replace("**", "x").replace("*", "x");
            boolean found = false;
            for (int i = 0; i < mapped.size() && !found; i++) {
                found = matcher.match(entry, mapped.get(i)) || matcher.match(mappedPatterns.get(i), sample);
            }
            assertThat(found).as("a mapped route for public entry " + entry).isTrue();
        }

        // and, route by route and method by method, what the list opens
        Set<String> open = new TreeSet<>();
        mappings.getHandlerMethods().keySet().forEach(info -> {
            if (info.getPathPatternsCondition() == null) return;
            Set<RequestMethod> verbs = info.getMethodsCondition().getMethods();
            for (String pattern : info.getPathPatternsCondition().getPatternValues()) {
                if (pattern.startsWith("/error") || pattern.startsWith("/v3/api-docs") || pattern.startsWith("/swagger-ui")) continue;
                if (pattern.startsWith("/platform/") && !pattern.startsWith("/platform/auth/")) continue;
                String path = pattern.replaceAll("\\{[^}]+}", UUID.randomUUID().toString());
                for (RequestMethod verb : verbs.isEmpty() ? EnumSet.allOf(RequestMethod.class) : verbs) {
                    if (jwtFilter.isPublic(verb.name(), path)) open.add(verb + " " + pattern);
                }
            }
        });
        assertThat(open).as("routes open without a token, not approved in SecurityRoutesTest.APPROVED_PUBLIC_ROUTES")
                .isSubsetOf(APPROVED_PUBLIC_ROUTES);
    }

    @Test
    @Order(1)
    void thePlatformConsoleRefusesOrganisationTokens() {
        String member = jwt.issue(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "OWNER", List.of("pwd"),
                java.time.Instant.now());
        List<String> checked = new ArrayList<>();
        mappings.getHandlerMethods().forEach((info, method) -> {
            if (info.getPathPatternsCondition() == null) return;
            for (String pattern : info.getPathPatternsCondition().getPatternValues()) {
                if (!pattern.startsWith("/platform/") || pattern.startsWith("/platform/auth/")) continue;
                String path = pattern.replaceAll("\\{[^}]+}", UUID.randomUUID().toString());
                Set<RequestMethod> verbs = info.getMethodsCondition().getMethods();
                for (RequestMethod verb : verbs.isEmpty() ? Set.of(RequestMethod.GET) : verbs) {
                    Object body = verb == RequestMethod.GET ? null : Map.of();
                    for (String token : Arrays.asList(null, "not.a.token", member)) {
                        Response refused = api.send(verb.name(), path, token, body, null);
                        String as = verb + " " + path + (token == null ? " without a token" : token.equals(member) ? " with an organisation token" : " with garbage");
                        assertThat(refused.status()).as(as).isEqualTo(401);
                        assertThat(refused.error()).as(as).isEqualTo("PLATFORM_UNAUTHENTICATED");
                    }
                    checked.add(verb + " " + path);
                }
            }
        });
        assertThat(checked).hasSizeGreaterThan(3);
    }

    @Test
    @Order(1)
    void pathsCannotPassForAPublicRoute() throws Exception {
        java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient();
        String base = "http://localhost:" + port + "/api/v1";
        for (String path : List.of("/platform/../me", "/platform/%2e%2e/me", "/platform/auth/../organisations",
                "/auth/login/../../me", "/swagger-ui/../me", "/v3/api-docs/../../me", "/reference/regions/..;/..;/me",
                "/auth/login;x=1/../../me", "/reference/regions%2F..%2F..%2Fme", "/platform/auth/..%2F..%2Fme", "//me",
                "/sectors/../me", "/auth/signup/%2e%2e/%2e%2e/organisation")) {
            var response = client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(base + path)).GET().build(),
                    java.net.http.HttpResponse.BodyHandlers.ofString());
            // refused by the firewall (400) or by the JWT filter for want of a token, nothing else
            if (response.statusCode() != 400) {
                assertThat(response.statusCode()).as(path).isEqualTo(401);
                assertThat(response.body()).as(path).contains("\"UNAUTHENTICATED\"");
            }
        }
        // decoded before matching: an encoded public route is still public, an encoded private one still private
        assertThat(api.get("/reference/%72egions", null).status()).isEqualTo(200);
        assertThat(api.get("/%6De", null).status()).isEqualTo(401);
    }

    @Autowired
    org.springframework.boot.actuate.endpoint.web.PathMappedEndpoints actuatorEndpoints;

    @Test
    @Order(1)
    void onlyHealthIsOpenOnTheActuator() {
        // exposed over the web: health and info (management.endpoints.web.exposure.include); info needs a token
        assertThat(actuatorEndpoints.getAllRootPaths()).containsExactlyInAnyOrder("health", "info");
        // reachable without a token (200, or 503 while a component such as mail is down, as in tests)
        assertThat(api.get("/actuator/health", null).status()).isIn(200, 503);
        for (String path : List.of("/actuator", "/actuator/info", "/actuator/env", "/actuator/health/../env")) {
            assertThat(api.get(path, null).status()).as(path).isIn(400, 401);
        }
    }
}
