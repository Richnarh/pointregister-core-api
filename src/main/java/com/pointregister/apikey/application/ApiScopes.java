package com.pointregister.apikey.application;

import com.pointregister.exception.ApiError;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Which scope a route needs when it is called with an API key. The route's first path segment picks the area; GET and
 * HEAD need {@code <area>:read}, every other method {@code <area>:write} (which includes read). A route in no area,
 * or on the blocked list, is never open to a key: deny by default ({@code ApiScopesTest} checks every controller route
 * is one or the other).
 */
public final class ApiScopes {
    private ApiScopes() {
    }

    public static final String READ = "read";
    public static final String WRITE = "write";

    /** An area: its code, what it covers, and whether a key may write in it at all. */
    public record Area(String code, String description, boolean writable) {
    }

    public static final List<Area> AREAS = List.of(
            new Area("register", "Assets (and their search), asset codes, locations, categories, fields, labels, media and uploads, imports, inventory, sites, the map and the dashboard", true),
            new Area("movements", "Movements, exits, approvals, transfers between organisations, third parties, disposals, custody and evidence", true),
            new Area("maintenance", "Work orders, maintenance plans, fault requests, parts, stores, store counts, service contracts, inspections, bookings and tracked dates", true),
            new Area("stocktake", "Stock-takes", true),
            new Area("finance", "Finance, depreciation runs, periods and tax", true),
            new Area("reports", "Reports (PDF and Excel); each also needs read on the area it reports on. Whole-organisation exports are not open to keys", true),
            new Area("sectors", "The sector modules: fleet, real estate, banking, business, construction and the others", true),
            new Area("organisation", "Branches (read and write); the organisation, its members, roles and sectors (read only)", true),
            new Area("audit", "The audit log (read only)", false));

    private static final Map<String, String> AREA_OF = new LinkedHashMap<>();
    /** Segments a key may only read, even with the area's write scope. */
    private static final Set<String> READ_ONLY = Set.of("organisation", "members", "roles", "sectors", "audit-log", "organisations");

    static {
        area("register", "assets", "asset-codes", "locations", "categories", "fields", "labels", "label-templates", "scan", "media", "imports",
                "inventory", "sites", "site-placements", "map", "dashboard", "reference");
        area("movements", "movements", "asset-exits", "approvals", "approval-rules", "org-transfers", "organisations",
                "third-parties", "disposals", "custody", "damage-reports", "evidence", "evidence-rules");
        area("maintenance", "work-orders", "maintenance", "maintenance-plans", "fault-requests", "parts", "part-movements",
                "stores", "store-counts", "service-contracts", "inspections", "inspection-templates", "bookings", "tracked-dates");
        area("stocktake", "stocktakes");
        area("finance", "finance", "depreciation-runs", "periods", "tax");
        area("reports", "reports");
        area("sectors", "agriculture", "banking", "biological-groups", "business", "construction", "criticality", "education",
                "energy", "fleet", "healthcare", "hospitality", "land", "machines", "manufacturing", "mining", "ngo",
                "public-sector", "real-estate", "religious", "rental", "retail", "telecom");
        area("organisation", "organisation", "branches", "members", "roles", "sectors");
        area("audit", "audit-log");
    }

    /**
     * Never open to a key, whatever its scopes: signing in and personal settings, people and access, billing, the
     * key and webhook settings themselves, devices and sync, setup, the platform console, and the public routes.
     */
    public static final Set<String> BLOCKED = Set.of("auth", "me", "invitations", "support-grants", "support-sessions",
            "billing", "prices", "enquiries", "sector-features", "landing-texts", "api-keys", "webhook-endpoints", "webhook-deliveries", "devices", "sync", "notifications",
            "setup", "platform", "saved-views", "storage", "public", "webhooks", "developer", "internal", "actuator",
            // a whole-organisation export and the global search cross every area: never for a key
            "exports", "search",
            // the legal pages are public; personal data requests are never a key's work
            "legal", "data-requests",
            "v3", "swagger-ui", "swagger-ui.html");

    private static void area(String code, String... segments) {
        for (String s : segments) {
            if (AREA_OF.put(s, code) != null) throw new IllegalStateException("Segment in two areas: " + s);
        }
    }

    /**
     * The decision for one request: the scopes it needs (all of them), or the refusal code when no scope opens it. A
     * report also needs read on the area it reports on.
     */
    public record Need(List<String> scopes, String refusal) {
        public Need {
            scopes = scopes == null ? List.of() : List.copyOf(scopes);
        }

        public boolean blocked() {
            return refusal != null;
        }

        /** The route's own scope (the first). */
        public String scope() {
            return scopes.isEmpty() ? null : scopes.getFirst();
        }

        /** The first scope {@code keyScopes} lacks, else null. */
        public String missing(List<String> keyScopes) {
            for (String s : scopes) if (!allows(keyScopes, s)) return s;
            return null;
        }
    }

    public static final String ROUTE_BLOCKED = "KEY_ROUTE_BLOCKED";

    /**
     * Reads open to every key, whatever its scopes (inside the blocked {@code developer} segment): the integration
     * contract and the webhook event list, so tools such as Postman can fetch them with the key.
     */
    public static final Set<String> OPEN_TO_EVERY_KEY = Set.of("/developer/openapi.json", "/developer/webhook-events");

    /** The scope {@code method path} needs (path within /api/v1, e.g. {@code /assets/123}). */
    public static Need need(String method, String path) {
        if (isRead(method) && OPEN_TO_EVERY_KEY.contains(path == null ? "" : path.toLowerCase(Locale.ROOT))) {
            return new Need(List.of(), null);
        }
        String segment = firstSegment(path);
        String area = AREA_OF.get(segment);
        if (area == null || BLOCKED.contains(segment)) return new Need(List.of(), ROUTE_BLOCKED);
        boolean read = isRead(method);
        if (!read && READ_ONLY.contains(segment)) return new Need(List.of(), ROUTE_BLOCKED);
        String own = area + ":" + (read ? READ : WRITE);
        if ("reports".equals(segment)) return new Need(withReported(own, secondSegment(path)), null);
        return new Need(List.of(own), null);
    }

    /** A report needs read on what it reports on: /reports/finance/..., /reports/maintenance/..., /reports/{type}. */
    private static List<String> withReported(String own, String second) {
        List<String> out = new ArrayList<>(List.of(own));
        switch (second) {
            case "finance" -> out.add("finance:read");
            case "maintenance" -> out.add("maintenance:read");
            case "stocktake" -> out.add("stocktake:read");
            case "movements" -> out.add("movements:read");
            // the audit pack holds the register, movements and the audit log
            case "audit-pack" -> out.addAll(List.of("register:read", "movements:read", "audit:read"));
            default -> out.add("register:read");
        }
        return out;
    }

    static String secondSegment(String path) {
        String p = path == null ? "" : path;
        String rest = p.startsWith("/") ? p.substring(1) : p;
        int slash = rest.indexOf('/');
        if (slash < 0) return "";
        String after = rest.substring(slash + 1);
        int end = after.indexOf('/');
        return (end < 0 ? after : after.substring(0, end)).toLowerCase(Locale.ROOT);
    }

    /** True when {@code segment} is covered by an area (and not blocked). */
    public static boolean mapped(String segment) {
        return AREA_OF.containsKey(segment) && !BLOCKED.contains(segment);
    }

    public static String firstSegment(String path) {
        String p = path == null ? "" : path;
        int start = p.startsWith("/") ? 1 : 0;
        int end = p.indexOf('/', start);
        return (end < 0 ? p.substring(start) : p.substring(start, end)).toLowerCase(Locale.ROOT);
    }

    static boolean isRead(String method) {
        return "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
    }

    /** True when the key's scopes include {@code needed}; a write scope includes the read of its area. */
    public static boolean allows(List<String> scopes, String needed) {
        if (scopes.contains(needed)) return true;
        if (needed.endsWith(":" + READ)) {
            String area = needed.substring(0, needed.length() - READ.length() - 1);
            return scopes.contains(area + ":" + WRITE);
        }
        return false;
    }

    /**
     * The scopes a key is given, checked: each {@code <area>:read} or {@code <area>:write} of a known area (400
     * {@code SCOPE_INVALID}), at least one (400 {@code SCOPES_REQUIRED}); a read is dropped when the same area's write is
     * there. Lower case, in the order of {@link #AREAS}.
     */
    public static List<String> normalise(List<String> requested) {
        Set<String> wanted = new LinkedHashSet<>();
        for (String raw : requested == null ? List.<String>of() : requested) {
            if (raw == null || raw.isBlank()) continue;
            String s = raw.strip().toLowerCase(Locale.ROOT);
            int colon = s.indexOf(':');
            String area = colon < 0 ? s : s.substring(0, colon);
            String access = colon < 0 ? "" : s.substring(colon + 1);
            Area a = AREAS.stream().filter(x -> x.code().equals(area)).findFirst().orElse(null);
            if (a == null || !(READ.equals(access) || WRITE.equals(access)) || (WRITE.equals(access) && !a.writable())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Unknown scope: " + raw.strip() + ". Scopes are <area>:read or <area>:write.",
                        "SCOPE_INVALID", Map.of("field", "scopes", "scope", raw.strip()));
            }
            wanted.add(s);
        }
        if (wanted.isEmpty()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give the key at least one scope.", "SCOPES_REQUIRED");
        }
        List<String> out = new ArrayList<>();
        for (Area a : AREAS) {
            if (wanted.contains(a.code() + ":" + WRITE)) out.add(a.code() + ":" + WRITE);
            else if (wanted.contains(a.code() + ":" + READ)) out.add(a.code() + ":" + READ);
        }
        return out;
    }
}
