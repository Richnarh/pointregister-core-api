package com.pointregister.demo.application;

import com.pointregister.apikey.application.ApiKeySecrets;
import com.pointregister.factory.CrudService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/**
 * API keys of the demo (Phase 11, V88), each acting as its own service member:
 * <ul>
 *     <li>Ridgeview: "Power BI reporting" (Viewer; register, reports and finance read), "SAP ERP sync" (Asset manager;
 *     register and movements write, finance read; 300 a minute; only from 196.216.0.0/16; expires in a year) and
 *     "Old helpdesk connector" (Field officer; maintenance write), revoked five weeks ago.</li>
 *     <li>Lakeside Academy: "School MIS sync" (Asset manager; register write, sectors read).</li>
 * </ul>
 * Each live key has 30 days of usage (requests and errors per hour) and a few hundred logged requests: mostly 200s,
 * some 201s, 404s, a scope refusal and a burst over the rate limit. The keys themselves are random and never shown:
 * create a key in the app to try the API. Once (an organisation with a key is left as it is).
 */
@Component
@ConditionalOnProperty(name = "pointregister.demo.enabled", havingValue = "true")
class DemoApiKeys {
    private final DemoOrganisations orgs;
    private final DemoSectorPacks packs;
    private final CrudService cs;

    DemoApiKeys(DemoOrganisations orgs, DemoSectorPacks packs, CrudService cs) {
        this.orgs = orgs;
        this.packs = packs;
        this.cs = cs;
    }

    private record Key(String name, String description, String role, List<String> scopes, int rateLimit, List<String> ips,
                       OffsetDateTime expiresAt, OffsetDateTime revokedAt, int perDay, List<String> routes) {
    }

    void ridgeview(DemoContext d) {
        if (orgs.has(d, "api_key")) return;
        OffsetDateTime now = AppTime.now();
        orgs.inOrganisation(d, () -> {
            add(d, new Key("Power BI reporting", "Nightly refresh of the asset and depreciation dashboards", "VIEWER",
                    List.of("register:read", "finance:read", "reports:read"), 120, List.of(), null, null, 180,
                    List.of("GET /assets", "GET /assets/{id}", "GET /finance/register", "GET /reports/asset-register", "GET /locations")));
            add(d, new Key("SAP ERP sync", "Creates assets from purchase orders and posts movements back", "ASSET_MANAGER",
                    List.of("register:write", "movements:write", "finance:read"), 300, List.of("196.216.0.0/16"),
                    now.plusYears(1), null, 420,
                    List.of("GET /assets", "POST /assets", "PATCH /assets/{id}", "POST /movements", "GET /movements/{id}", "GET /categories")));
            add(d, new Key("Old helpdesk connector", "Opened work orders from the old helpdesk; replaced in October", "FIELD_OFFICER",
                    List.of("maintenance:write"), 60, List.of(), null, now.minusDays(36), 60,
                    List.of("POST /work-orders", "GET /work-orders/{id}")));
            return null;
        });
    }

    void pilots() {
        DemoContext d = packs.pilotOf("EDUCATION");
        if (d == null || orgs.has(d, "api_key")) return;
        orgs.inOrganisation(d, () -> {
            add(d, new Key("School MIS sync", "Keeps the pupils' device loans in step with the school MIS", "ASSET_MANAGER",
                    List.of("register:write", "sectors:read"), 120, List.of(), null, null, 90,
                    List.of("GET /assets", "GET /education/loans", "POST /assets", "GET /education/pupils")));
            return null;
        });
    }

    private void add(DemoContext d, Key k) {
        UUID keyId = JavaUtils.genId();
        UUID userId = JavaUtils.genId();
        UUID membershipId = JavaUtils.genId();
        OffsetDateTime created = AppTime.now().minusDays(k.revokedAt() != null ? 200 : 60);
        cs.sql("""
                        INSERT INTO app_user (id, email, full_name, status, service, created_at, created_by)
                        VALUES (:id, :email, :name, 'DISABLED', true, :at, :by)""")
                .param("id", userId).param("email", "key-" + keyId + "@api-keys.pointregister.invalid")
                .param("name", "API key: " + k.name()).param("at", created).param("by", d.email("owner")).update();
        cs.sql("""
                        INSERT INTO membership (id, organisation_id, user_id, role_code, status, home_branch_id, branch_scope, service,
                                                joined_at, created_at, created_by)
                        VALUES (:id, :org, :user, :role, :status, :home, 'ALL', true, :at, :at, :by)""")
                .param("id", membershipId).param("org", d.org).param("user", userId).param("role", k.role())
                .param("status", k.revokedAt() == null ? "ACTIVE" : "REMOVED").param("home", d.branch.get("head"))
                .param("at", created).param("by", d.email("owner")).update();
        ApiKeySecrets.Generated secret = ApiKeySecrets.generate();
        OffsetDateTime lastUsed = k.revokedAt() != null ? k.revokedAt().minusHours(3) : AppTime.now().minusMinutes(7);
        cs.sql("""
                        INSERT INTO api_key (id, organisation_id, membership_id, name, description, prefix, key_hash, status, scopes,
                                             rate_limit, allowed_ips, expires_at, last_used_at, revoked_at, revoked_by, created_at, created_by)
                        VALUES (:id, :org, :member, :name, :description, :prefix, :hash, :status, CAST(:scopes AS text[]), :rate,
                                CAST(:ips AS text[]), :expires, :lastUsed, :revoked, :revokedBy, :at, :by)""")
                .param("id", keyId).param("org", d.org).param("member", membershipId).param("name", k.name())
                .param("description", k.description()).param("prefix", secret.prefix()).param("hash", ApiKeySecrets.hash(secret.key()))
                .param("status", k.revokedAt() == null ? "ACTIVE" : "REVOKED")
                .param("scopes", "{" + String.join(",", k.scopes()) + "}").param("rate", k.rateLimit())
                .param("ips", "{" + String.join(",", k.ips()) + "}").param("expires", k.expiresAt()).param("lastUsed", lastUsed)
                .param("revoked", k.revokedAt()).param("revokedBy", k.revokedAt() == null ? null : d.email("owner"))
                .param("at", created).param("by", d.email("owner")).update();
        traffic(d, keyId, secret.prefix(), k, lastUsed);
    }

    /** Hourly counts for the 30 days before the key's last use, and about 10 logged requests a day. */
    private void traffic(DemoContext d, UUID keyId, String prefix, Key k, OffsetDateTime lastUsed) {
        Random random = new Random(prefix.hashCode());
        OffsetDateTime end = lastUsed.withOffsetSameInstant(ZoneOffset.UTC).truncatedTo(ChronoUnit.HOURS);
        for (int day = 29; day >= 0; day--) {
            OffsetDateTime dayStart = end.minusDays(day).truncatedTo(ChronoUnit.DAYS);
            boolean weekend = dayStart.getDayOfWeek().getValue() >= 6;
            for (int hour = 0; hour < 24; hour++) {
                OffsetDateTime minute = dayStart.plusHours(hour);
                if (minute.isAfter(end)) break;
                boolean working = hour >= 6 && hour <= 18;
                int requests = (int) Math.round(k.perDay() / 24.0 * (working ? 1.6 : 0.3) * (weekend ? 0.4 : 1.0) * (0.6 + random.nextDouble() * 0.8));
                if (requests == 0) continue;
                int errors = random.nextInt(100) < 15 ? 1 + random.nextInt(Math.max(1, requests / 10)) : 0;
                cs.sql("""
                                INSERT INTO api_key_usage (id, organisation_id, api_key_id, minute, requests, errors, created_at)
                                VALUES (:id, :org, :key, :minute, :requests, :errors, :minute)""")
                        .param("id", JavaUtils.genId()).param("org", d.org).param("key", keyId).param("minute", minute)
                        .param("requests", requests).param("errors", Math.min(errors, requests)).update();
            }
            int logged = weekend ? 4 : 10;
            for (int i = 0; i < logged; i++) {
                OffsetDateTime at = dayStart.plusHours(6 + random.nextInt(12)).plusMinutes(random.nextInt(60)).plusSeconds(random.nextInt(60));
                if (at.isAfter(lastUsed)) continue;
                String route = k.routes().get(random.nextInt(k.routes().size()));
                String method = route.substring(0, route.indexOf(' '));
                String pattern = route.substring(route.indexOf(' ') + 1);
                int roll = random.nextInt(100);
                int status = roll < 3 ? 404 : roll < 5 ? 422 : "POST".equals(method) ? 201 : 200;
                String path = pattern.replace("{id}", UUID.nameUUIDFromBytes((prefix + i + day).getBytes()).toString());
                log(d, keyId, method, status == 404 ? null : pattern, path, status, 20 + random.nextInt(status == 200 ? 400 : 120),
                        k.ips().isEmpty() ? "41.215.160." + (10 + random.nextInt(40)) : "196.216.14." + (2 + random.nextInt(20)), at);
            }
        }
        // a key asked for something outside its scopes, and a burst over the limit, a week ago
        OffsetDateTime week = end.minusDays(7).withHour(10).withMinute(14);
        String ip = k.ips().isEmpty() ? "41.215.160.12" : "196.216.14.3";
        log(d, keyId, "POST", null, k.scopes().contains("maintenance:write") ? "/disposals" : "/work-orders", 403, 4, ip, week);
        for (int i = 0; i < 3; i++) log(d, keyId, "GET", null, "/assets", 429, 2, ip, week.plusMinutes(1).plusSeconds(55 + i));
    }

    private void log(DemoContext d, UUID keyId, String method, String route, String path, int status, int ms, String ip, OffsetDateTime at) {
        cs.sql("""
                        INSERT INTO api_key_request (id, organisation_id, api_key_id, method, route, path, status, duration_ms, ip,
                                                     request_id, created_at)
                        VALUES (:id, :org, :key, :method, :route, :path, :status, :ms, :ip, :rid, :at)""")
                .param("id", JavaUtils.genId()).param("org", d.org).param("key", keyId).param("method", method)
                .param("route", route).param("path", path).param("status", status).param("ms", ms).param("ip", ip)
                .param("rid", UUID.randomUUID().toString().substring(0, 16)).param("at", at).update();
    }
}
