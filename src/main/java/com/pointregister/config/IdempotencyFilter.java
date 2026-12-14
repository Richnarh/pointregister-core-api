package com.pointregister.config;

import com.pointregister.utils.ApiResponse;
import com.pointregister.utils.JavaUtils;
import com.pointregister.utils.RequestContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * {@code Idempotency-Key} on POSTs that create something (offline-ready clients retry safely): the first request with
 * a key runs and its response is kept 24 hours; a repeat with the same key and the same request gets that response
 * again ({@code Idempotency-Replayed: true}); the same key with a different request is 422; a repeat while the first
 * still runs is 409. Keys are per organisation and person. Runs after the security filters (it needs the signed-in
 * context) and skips {@code /auth/*}, whose responses set cookies that cannot be replayed.
 */
public class IdempotencyFilter extends OncePerRequestFilter {
    public static final String HEADER = "Idempotency-Key";
    private static final Pattern VALID_KEY = Pattern.compile("^[A-Za-z0-9_.:-]{8,128}$");
    private static final int MAX_BODY = 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final IdempotencyStore store;

    public IdempotencyFilter(IdempotencyStore store) {
        this.store = store;
    }

    /**
     * The POSTs that create something. Opt-in: a response is stored for 24 hours, so endpoints that return secrets
     * (recovery codes, authenticator keys, tokens) must never be listed. Add new create endpoints here.
     */
    static final java.util.Set<String> CREATE_ENDPOINTS = java.util.Set.of("/branches", "/invitations", "/organisation/verification",
            "/organisation/sectors", "/categories", "/fields", "/fleet/drivers", "/fleet/fuel", "/fleet/trips", "/fleet/accidents", "/real-estate/leases", "/real-estate/documents", "/manufacturing/cycles", "/banking/data-wipes", "/public-sector/embossing-checks", "/public-sector/board-surveys", "/land/documents", "/religious/donations/letters", "/religious/postings", "/religious/resolutions", "/agriculture/seasons", "/telecom/cpe", "/hospitality/rooms", "/hospitality/damage", "/hospitality/par-stock/entries", "/energy/certificates", "/energy/hse/rounds", "/energy/hse/actions", "/ngo/donors", "/ngo/grants", "/ngo/donor-approvals", "/ngo/handovers", "/retail/volumes", "/retail/recovery/requests", "/rental/charges", "/education/pupils", "/education/loans", "/education/loans/class", "/education/terms", "/education/charges", "/business/requests", "/business/policies", "/business/claims", "/business/clearances", "/construction/projects", "/construction/hires", "/construction/plant-logs", "/construction/statutory",
            "/locations", "/assets", "/imports",
            "/media", "/saved-views", "/label-templates", "/evidence-rules", "/approval-rules", "/asset-exits", "/movements", "/third-parties", "/stocktakes",
            "/org-transfers", "/maintenance-plans", "/work-orders", "/fault-requests", "/stores", "/parts", "/part-movements", "/service-contracts", "/organisation/reminder-rules", "/disposals", "/store-counts", "/map/features", "/inspection-templates", "/inspections", "/bookings", "/sites", "/biological-groups",
            "/exports", "/devices", "/data-requests", "/me/data-requests");

    /** Creates under a record (a group's movements, counts and valuations; a site's placements and audits). */
    static final java.util.List<java.util.regex.Pattern> CREATE_PATTERNS = java.util.List.of(
            java.util.regex.Pattern.compile("^/biological-groups/[0-9a-fA-F-]{36}/(movements|counts|valuations)$"),
            java.util.regex.Pattern.compile("^/sites/[0-9a-fA-F-]{36}/(placements|audits)$"),
            // a damage report of an asset (its own record: a retry must not open a second report)
            java.util.regex.Pattern.compile("^/assets/[0-9a-fA-F-]{36}/damage-reports$"),
            java.util.regex.Pattern.compile("^/machines/[0-9a-fA-F-]{36}/parts$"),
            java.util.regex.Pattern.compile("^/construction/projects/[0-9a-fA-F-]{36}/allocations$"),
            java.util.regex.Pattern.compile("^/banking/licences/[0-9a-fA-F-]{36}/seats$"),
            java.util.regex.Pattern.compile("^/land/parcels/[0-9a-fA-F-]{36}/(payments|hearings|patrols)$"),
            java.util.regex.Pattern.compile("^/religious/rentals/[0-9a-fA-F-]{36}/payments$"),
            java.util.regex.Pattern.compile("^/agriculture/seasons/[0-9a-fA-F-]{36}/tasks$"),
            java.util.regex.Pattern.compile("^/telecom/racks/[0-9a-fA-F-]{36}/mounts$"),
            java.util.regex.Pattern.compile("^/hospitality/rooms/[0-9a-fA-F-]{36}/checklists$"),
            java.util.regex.Pattern.compile("^/rental/bookings/[0-9a-fA-F-]{36}/returns$"),
            java.util.regex.Pattern.compile("^/business/policies/[0-9a-fA-F-]{36}/renew$"));

    static boolean creates(String path) {
        return CREATE_ENDPOINTS.contains(path) || CREATE_PATTERNS.stream().anyMatch(p -> p.matcher(path).matches());
    }

    /**
     * Responses worth replaying: success only. A refusal (400, 404) may not hold on a retry (a file confirmed since, a
     * clock put right), so a retry with the same key runs again.
     */
    static boolean replayable(int status) {
        return status >= 200 && status < 300;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !"POST".equalsIgnoreCase(request.getMethod()) || request.getHeader(HEADER) == null || !creates(path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        RequestContext ctx = RequestContext.find().orElse(null);
        if (ctx == null || ctx.enrolOnly() || ctx.isSupport()) {
            chain.doFilter(request, response);
            return;
        }
        String key = request.getHeader(HEADER).trim();
        if (!VALID_KEY.matcher(key).matches()) {
            write(response, HttpStatus.BAD_REQUEST, "Idempotency-Key must be 8 to 128 letters, digits, dots, dashes, colons or underscores.",
                    "IDEMPOTENCY_KEY_INVALID");
            return;
        }
        byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
        if (body.length > MAX_BODY) {
            write(response, HttpStatus.PAYLOAD_TOO_LARGE, "The request is too large.", "REQUEST_TOO_LARGE");
            return;
        }
        String path = request.getRequestURI().substring(request.getContextPath().length());
        String hash = JavaUtils.sha256(request.getMethod() + " " + path + "?" + (request.getQueryString() == null ? "" : request.getQueryString())
                + "\n" + new String(body, StandardCharsets.UTF_8));

        IdempotencyStore.Outcome outcome = store.begin(key, hash);
        switch (outcome.kind()) {
            case REPLAY -> {
                response.setStatus(outcome.statusCode());
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                response.setHeader("Idempotency-Replayed", "true");
                response.getWriter().write(outcome.body());
                return;
            }
            case MISMATCH -> {
                write(response, HttpStatus.UNPROCESSABLE_CONTENT, "This Idempotency-Key was used for a different request.", "IDEMPOTENCY_KEY_REUSED");
                return;
            }
            case IN_PROGRESS -> {
                write(response, HttpStatus.CONFLICT, "The first request with this Idempotency-Key is still running.", "IDEMPOTENCY_IN_PROGRESS");
                return;
            }
            case STARTED -> {
                // runs below
            }
        }

        ContentCachingResponseWrapper cached = new ContentCachingResponseWrapper(response);
        boolean stored = false;
        try {
            chain.doFilter(new CachedBody(request, body), cached);
            int status = cached.getStatus();
            String type = cached.getContentType();
            // a response that sets a cookie cannot be replayed faithfully, so it is never kept
            if (replayable(status) && type != null && type.startsWith(MediaType.APPLICATION_JSON_VALUE)
                    && cached.getHeaders("Set-Cookie").isEmpty()) {
                store.complete(key, status, new String(cached.getContentAsByteArray(), StandardCharsets.UTF_8));
                stored = true;
            }
        } finally {
            if (!stored) store.abandon(key);
            cached.copyBodyToResponse();
        }
    }

    private static void write(HttpServletResponse response, HttpStatus status, String message, String code) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(JSON.writeValueAsString(ApiResponse.error(message, status, code)));
    }

    /** The request with its body read once and replayed to the controller. */
    private static final class CachedBody extends HttpServletRequestWrapper {
        private final byte[] body;

        CachedBody(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream in = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return in.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener listener) {
                    throw new UnsupportedOperationException();
                }

                @Override
                public int read() {
                    return in.read();
                }

                @Override
                public int read(byte[] b, int off, int len) {
                    return in.read(b, off, len);
                }
            };
        }

        @Override
        public java.io.BufferedReader getReader() {
            return new java.io.BufferedReader(new java.io.InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
        }
    }
}
