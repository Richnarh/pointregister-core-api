package com.pointregister.apikey.application;

import com.pointregister.access.application.MemberService;
import com.pointregister.access.domain.Membership;
import com.pointregister.apikey.domain.ApiKey;
import com.pointregister.audit.application.AuditService;
import com.pointregister.config.Auditor;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.records.PagedResult;
import com.pointregister.factory.Pagination;
import com.pointregister.factory.QueryBuilder;
import com.pointregister.factory.Row;
import com.pointregister.identity.application.ServiceUsers;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import com.pointregister.utils.RequestContext;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The organisation's API keys ({@code /api-keys}). A key is created with its service member (a service user and a
 * membership with a role, branches and sectors, checked as for an invitation) and shown once; afterwards only its
 * prefix. Rotation gives a new secret, the old one working for up to 24 hours more; revoking removes the membership.
 * Keys whose member reaches beyond the actor's branches or sectors answer 404, as members do.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class ApiKeyService {
    public static final int DEFAULT_RATE_LIMIT = 120;
    public static final int MAX_RATE_LIMIT = 600;
    public static final int MAX_GRACE_HOURS = 24;
    public static final int MAX_USAGE_DAYS = 90;

    private final CrudService cs;
    private final MemberService members;
    private final ServiceUsers users;
    private final AuditService audit;
    private final com.pointregister.billing.application.BillingGuard billing;

    public ApiKeyService(CrudService cs, MemberService members, ServiceUsers users, AuditService audit,
                         com.pointregister.billing.application.BillingGuard billing) {
        this.billing = billing;
        this.cs = cs;
        this.members = members;
        this.users = users;
        this.audit = audit;
    }

    public enum ShownStatus { ACTIVE, REVOKED, EXPIRED }

    public record KeyRequest(String name, String description, String roleCode, UUID homeBranchId, Membership.BranchScope branchScope,
                             List<UUID> branchIds, Membership.SectorScope sectorScope, List<String> sectorCodes,
                             List<String> scopes, Integer rateLimit, OffsetDateTime expiresAt, List<String> allowedIps,
                             Long version) {
    }

    public record KeyView(UUID id, String name, String description, String prefix, ShownStatus status, List<String> scopes,
                          int rateLimit, List<String> allowedIps, OffsetDateTime expiresAt, OffsetDateTime lastUsedAt,
                          OffsetDateTime previousExpiresAt, OffsetDateTime revokedAt, String revokedBy,
                          String roleCode, UUID homeBranchId, Membership.BranchScope branchScope, List<UUID> branchIds,
                          Membership.SectorScope sectorScope, List<String> sectorCodes,
                          OffsetDateTime createdAt, String createdBy, long version, boolean idle) {
    }

    /** A key as created or rotated: the only time {@code key} is shown. */
    public record CreatedKey(KeyView apiKey, String key) {
    }

    // ---- reads

    public PagedResult<KeyView> list(Pageable pageable, ShownStatus status, String q) {
        List<UUID> reachable = members.serviceMembersInScope();
        if (reachable.isEmpty()) return Pagination.page(List.<KeyView>of(), pageable);
        QueryBuilder<ApiKey> query = ApiKey.query(cs.getEm()).whereIn(ApiKey._membershipId, reachable);
        OffsetDateTime now = AppTime.now();
        if (status == ShownStatus.REVOKED) {
            query.andWhere(ApiKey._status, ApiKey.Status.REVOKED);
        } else if (status != null) {
            query.andWhere(ApiKey._status, ApiKey.Status.ACTIVE);
        }
        List<ApiKey> all = query.orderByDesc(ApiKey._createdAt).list();
        String needle = JavaUtils.trimToNull(q) == null ? null : q.strip().toLowerCase(Locale.ROOT);
        List<ApiKey> shown = all.stream()
                .filter(k -> status == null || shownStatus(k, now) == status)
                .filter(k -> needle == null || k.getName().toLowerCase(Locale.ROOT).contains(needle)
                        || k.getPrefix().toLowerCase(Locale.ROOT).contains(needle))
                .toList();
        PagedResult<ApiKey> page = Pagination.page(shown, pageable);
        return Pagination.withContent(page, views(page.pageResult()));
    }

    public KeyView get(UUID id) {
        return views(List.of(find(id))).getFirst();
    }

    // ---- writes

    @Transactional(noRollbackFor = ApiError.class)
    public CreatedKey create(KeyRequest in) {
        RequestContext ctx = requireManager();
        String name = name(in.name());
        String description = description(in.description());
        List<String> scopes = ApiScopes.normalise(in.scopes());
        // no rate sent: the default, or the plan's most when that is lower (never a 402 for a rate nobody asked for)
        int rate = in.rateLimit() != null ? rateLimit(in.rateLimit())
                : Math.max(1, Math.min(DEFAULT_RATE_LIMIT, billing.apiAllowance(ctx.organisationId()).rateLimit()));
        OffsetDateTime expires = expiry(in.expiresAt());
        List<String> ips = ApiKeySecrets.normaliseIps(in.allowedIps());
        // the plan: how many keys, and how fast one may go (402 PLAN_LIMIT)
        billing.requireApiKeyRoom(ctx.organisationId(), rate);

        ApiKey key = new ApiKey();
        UUID keyId = key.ensureId();
        UUID userId = users.create(keyId, name);
        UUID home = in.homeBranchId() != null ? in.homeBranchId()
                : cs.getById(Membership.class, ctx.membershipId()).getHomeBranchId();
        Membership member = members.createService(userId, in.roleCode(), home, in.branchScope(), in.branchIds(),
                in.sectorScope(), in.sectorCodes());

        ApiKeySecrets.Generated secret = ApiKeySecrets.generate();
        key.setMembershipId(member.getId());
        key.setName(name);
        key.setDescription(description);
        key.setPrefix(secret.prefix());
        key.setKeyHash(ApiKeySecrets.hash(secret.key()));
        key.setScopes(scopes);
        key.setRateLimit(rate);
        key.setExpiresAt(expires);
        key.setAllowedIps(ips);
        cs.save(key);
        cs.flush();
        audit.record(ctx.organisationId(), ctx.userId(), "API_KEY_CREATED", "api_key", key.getId(),
                Map.of("name", name, "prefix", secret.prefix(), "role", member.getRoleCode(), "scopes", scopes));
        return new CreatedKey(get(key.getId()), secret.key());
    }

    @Transactional(noRollbackFor = ApiError.class)
    public KeyView update(UUID id, KeyRequest in) {
        ApiKey key = find(id);
        requireManager();
        requireVersion(key, in.version());
        if (key.getStatus() == ApiKey.Status.REVOKED) {
            throw new ApiError(HttpStatus.CONFLICT, "This key was revoked; create a new one.", "KEY_REVOKED");
        }
        // every check first, then the changes: an ApiError keeps the transaction, so nothing may be half applied
        String name = in.name() == null ? null : name(in.name());
        String description = in.description() == null ? null : description(in.description());
        List<String> scopes = in.scopes() == null ? null : ApiScopes.normalise(in.scopes());
        Integer rate = in.rateLimit() == null ? null : rateLimit(in.rateLimit());
        OffsetDateTime expires = in.expiresAt() == null ? null : expiry(in.expiresAt());
        List<String> ips = in.allowedIps() == null ? null : ApiKeySecrets.normaliseIps(in.allowedIps());
        // a faster key needs a plan that allows it (402 PLAN_LIMIT)
        if (rate != null && rate > key.getRateLimit()) billing.requireApiRate(key.getOrganisationId(), rate);
        // the member's own checks come before its changes
        members.updateService(key.getMembershipId(), in.roleCode(), in.homeBranchId(), in.branchScope(), in.branchIds(),
                in.sectorScope(), in.sectorCodes());
        if (name != null && !name.equals(key.getName())) {
            key.setName(name);
            Membership m = cs.getById(Membership.class, key.getMembershipId());
            users.rename(m.getUserId(), name);
        }
        if (description != null) key.setDescription(description);
        if (scopes != null) key.setScopes(scopes);
        if (rate != null) key.setRateLimit(rate);
        if (expires != null) key.setExpiresAt(expires);
        if (ips != null) key.setAllowedIps(ips);
        // a change of the member alone (role, branches, sectors) is a change of the key: its version moves too
        if (in.roleCode() != null || in.homeBranchId() != null || in.branchScope() != null || in.branchIds() != null
                || in.sectorScope() != null || in.sectorCodes() != null) {
            cs.getEm().lock(key, jakarta.persistence.LockModeType.OPTIMISTIC_FORCE_INCREMENT);
        }
        cs.save(key);
        cs.flush();
        return get(key.getId());
    }

    /** Clears the key's expiry (PATCH cannot send null for "never"). */
    @Transactional(noRollbackFor = ApiError.class)
    public KeyView clearExpiry(UUID id, Long version) {
        ApiKey key = find(id);
        requireManager();
        requireVersion(key, version);
        if (key.getStatus() == ApiKey.Status.REVOKED) {
            throw new ApiError(HttpStatus.CONFLICT, "This key was revoked; create a new one.", "KEY_REVOKED");
        }
        key.setExpiresAt(null);
        cs.save(key);
        cs.flush();
        return get(key.getId());
    }

    /** A new secret for the key; the old one keeps working for {@code graceHours} (0 to 24). */
    @Transactional(noRollbackFor = ApiError.class)
    public CreatedKey rotate(UUID id, Long version, Integer graceHours) {
        ApiKey key = find(id);
        RequestContext ctx = requireManager();
        requireVersion(key, version);
        if (key.getStatus() == ApiKey.Status.REVOKED) {
            throw new ApiError(HttpStatus.CONFLICT, "This key was revoked; create a new one.", "KEY_REVOKED");
        }
        int grace = graceHours == null ? 0 : graceHours;
        if (grace < 0 || grace > MAX_GRACE_HOURS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The old key may keep working for 0 to 24 hours.", "GRACE_INVALID",
                    Map.of("field", "graceHours", "max", MAX_GRACE_HOURS));
        }
        String fresh = ApiKeySecrets.rotate(key.getPrefix());
        if (grace > 0) {
            key.setPreviousHash(key.getKeyHash());
            key.setPreviousExpiresAt(AppTime.now().plusHours(grace));
        } else {
            key.setPreviousHash(null);
            key.setPreviousExpiresAt(null);
        }
        key.setKeyHash(ApiKeySecrets.hash(fresh));
        cs.save(key);
        cs.flush();
        audit.record(ctx.organisationId(), ctx.userId(), "API_KEY_ROTATED", "api_key", key.getId(),
                Map.of("prefix", key.getPrefix(), "graceHours", grace));
        return new CreatedKey(get(key.getId()), fresh);
    }

    /** Revokes the key at once (and any old secret still in its grace period); its service member is removed. */
    @Transactional(noRollbackFor = ApiError.class)
    public KeyView revoke(UUID id, Long version) {
        ApiKey key = find(id);
        RequestContext ctx = requireManager();
        requireVersion(key, version);
        if (key.getStatus() == ApiKey.Status.REVOKED) return get(key.getId());
        key.setStatus(ApiKey.Status.REVOKED);
        key.setRevokedAt(AppTime.now());
        key.setRevokedBy(Auditor.current());
        key.setPreviousHash(null);
        key.setPreviousExpiresAt(null);
        cs.save(key);
        cs.flush();
        members.removeService(key.getMembershipId());
        audit.record(ctx.organisationId(), ctx.userId(), "API_KEY_REVOKED", "api_key", key.getId(),
                Map.of("prefix", key.getPrefix(), "name", key.getName()));
        return get(key.getId());
    }

    // ---- usage

    public record RequestView(UUID id, String method, String route, String path, int status, int durationMs, String ip,
                              String requestId, OffsetDateTime at) {
    }

    /** The key's logged requests, newest first: {@code statusClass} 2xx, 3xx, 4xx or 5xx; {@code from}/{@code to} inclusive days (UTC). */
    public PagedResult<RequestView> requests(UUID id, Pageable pageable, String statusClass, String method, LocalDate from, LocalDate to) {
        ApiKey key = find(id);
        StringBuilder sql = new StringBuilder("""
                SELECT id, method, route, path, status, duration_ms, ip, request_id, created_at FROM api_key_request
                WHERE organisation_id = :org AND api_key_id = :key""");
        Map<String, Object> p = new HashMap<>();
        p.put("org", key.getOrganisationId());
        p.put("key", key.getId());
        if (statusClass != null && !statusClass.isBlank()) {
            String c = statusClass.strip().toLowerCase(Locale.ROOT);
            if (!c.matches("^[1-5]xx$")) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Status is 2xx, 3xx, 4xx or 5xx.", "STATUS_INVALID");
            }
            int base = (c.charAt(0) - '0') * 100;
            sql.append(" AND status >= :lo AND status < :hi");
            p.put("lo", base);
            p.put("hi", base + 100);
        }
        if (method != null && !method.isBlank()) {
            sql.append(" AND method = :method");
            p.put("method", method.strip().toUpperCase(Locale.ROOT));
        }
        if (from != null) {
            sql.append(" AND created_at >= :from");
            p.put("from", from.atStartOfDay().atOffset(ZoneOffset.UTC));
        }
        if (to != null) {
            sql.append(" AND created_at < :to");
            p.put("to", to.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC));
        }
        sql.append(" ORDER BY created_at DESC, id DESC");
        return Pagination.nativePage(cs.sql(sql.toString()).params(p), pageable, r -> new RequestView((UUID) r.get("id"),
                r.getString("method"), r.getString("route"), r.getString("path"), r.intValue("status"), r.intValue("duration_ms"),
                r.getString("ip"), r.getString("request_id"), r.getOffsetDateTime("created_at")));
    }

    public record UsageDay(LocalDate day, long requests, long errors) {
    }

    public record Usage(UUID apiKeyId, int days, long requests, long errors, List<UsageDay> byDay) {
    }

    /** Requests and errors per day (UTC) for the last {@code days} days, today included (1 to 90). */
    public Usage usage(UUID id, int days) {
        ApiKey key = find(id);
        if (days < 1 || days > MAX_USAGE_DAYS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Usage covers 1 to 90 days.", "DAYS_INVALID", Map.of("field", "days", "max", MAX_USAGE_DAYS));
        }
        LocalDate today = AppTime.now().withOffsetSameInstant(ZoneOffset.UTC).toLocalDate();
        LocalDate first = today.minusDays(days - 1L);
        Map<LocalDate, long[]> by = new LinkedHashMap<>();
        for (LocalDate d = first; !d.isAfter(today); d = d.plusDays(1)) by.put(d, new long[2]);
        cs.sql("""
                        SELECT CAST(date_trunc('day', minute AT TIME ZONE 'UTC') AS date) AS day, sum(requests) AS requests, sum(errors) AS errors
                        FROM api_key_usage WHERE organisation_id = :org AND api_key_id = :key AND minute >= :since
                        GROUP BY 1""")
                .param("org", key.getOrganisationId()).param("key", key.getId())
                .param("since", first.atStartOfDay().atOffset(ZoneOffset.UTC))
                .list(r -> r)
                .forEach(r -> {
                    long[] v = by.get(r.getLocalDate("day"));
                    if (v != null) {
                        v[0] = r.longValue("requests");
                        v[1] = r.longValue("errors");
                    }
                });
        List<UsageDay> out = new ArrayList<>();
        long requests = 0;
        long errors = 0;
        for (Map.Entry<LocalDate, long[]> e : by.entrySet()) {
            out.add(new UsageDay(e.getKey(), e.getValue()[0], e.getValue()[1]));
            requests += e.getValue()[0];
            errors += e.getValue()[1];
        }
        return new Usage(key.getId(), days, requests, errors, out);
    }

    // ---- helpers

    /** 404 for another organisation's key and for a key whose member reaches beyond the actor. */
    private ApiKey find(UUID id) {
        ApiKey key = cs.findById(ApiKey.class, id)
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "API key not found with id: " + id, "NOT_FOUND"));
        members.requireServiceInScope(key.getMembershipId());
        return key;
    }

    /** Keys are changed by people only: never by a key, never in a support session, always after a recent sign-in. */
    private static RequestContext requireManager() {
        RequestContext ctx = RequestContext.current();
        if (ctx.isSupport()) {
            throw new ApiError(HttpStatus.FORBIDDEN, "API keys are not changed in a support session.", "NOT_IN_SUPPORT_SESSION");
        }
        return RequestContext.requireRecentAuth();
    }

    private static void requireVersion(ApiKey key, Long version) {
        if (version == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        }
        if (version != key.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This key was changed by someone else. Reload and try again.", "VERSION_CONFLICT");
        }
    }

    static String name(String raw) {
        String name = JavaUtils.trimToNull(raw);
        if (name == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the key a name.", "NAME_REQUIRED", Map.of("field", "name"));
        if (name.length() > 80) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The name is too long.", "FIELD_TOO_LONG", Map.of("field", "name", "max", 80));
        }
        return name;
    }

    static String description(String raw) {
        String d = JavaUtils.trimToNull(raw);
        if (d != null && d.length() > 500) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The description is too long.", "FIELD_TOO_LONG", Map.of("field", "description", "max", 500));
        }
        return d;
    }

    static int rateLimit(Integer raw) {
        int rate = raw == null ? DEFAULT_RATE_LIMIT : raw;
        if (rate < 1 || rate > MAX_RATE_LIMIT) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The rate limit is 1 to 600 requests a minute.", "RATE_LIMIT_INVALID",
                    Map.of("field", "rateLimit", "max", MAX_RATE_LIMIT));
        }
        return rate;
    }

    static OffsetDateTime expiry(OffsetDateTime raw) {
        if (raw != null && !raw.isAfter(AppTime.now())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The expiry must be in the future.", "EXPIRY_INVALID", Map.of("field", "expiresAt"));
        }
        return raw;
    }

    static ShownStatus shownStatus(ApiKey k, OffsetDateTime now) {
        if (k.getStatus() == ApiKey.Status.REVOKED) return ShownStatus.REVOKED;
        return k.getExpiresAt() != null && !k.getExpiresAt().isAfter(now) ? ShownStatus.EXPIRED : ShownStatus.ACTIVE;
    }

    private List<KeyView> views(Collection<ApiKey> keys) {
        Map<UUID, MemberService.ServiceReach> reach = members.serviceReach(keys.stream().map(ApiKey::getMembershipId).toList());
        OffsetDateTime now = AppTime.now();
        // last use is written by native SQL: read it fresh, never from the persistence context
        Map<UUID, OffsetDateTime> lastUsed = new HashMap<>();
        if (!keys.isEmpty()) {
            cs.sql("SELECT id, last_used_at FROM api_key WHERE id IN (:ids)")
                    .param("ids", keys.stream().map(ApiKey::getId).toList())
                    .list(r -> r).forEach((Row r) -> lastUsed.put((UUID) r.get("id"), r.getOffsetDateTime("last_used_at")));
        }
        return keys.stream().map(k -> {
            MemberService.ServiceReach m = reach.get(k.getMembershipId());
            return new KeyView(k.getId(), k.getName(), k.getDescription(), k.getPrefix(), shownStatus(k, now), List.copyOf(k.getScopes()),
                    k.getRateLimit(), List.copyOf(k.getAllowedIps()), k.getExpiresAt(), lastUsed.get(k.getId()),
                    k.getPreviousExpiresAt() != null && k.getPreviousExpiresAt().isAfter(now) ? k.getPreviousExpiresAt() : null,
                    k.getRevokedAt(), k.getRevokedBy(),
                    m == null ? null : m.roleCode(), m == null ? null : m.homeBranchId(), m == null ? null : m.branchScope(),
                    m == null ? List.of() : m.branchIds(), m == null ? null : m.sectorScope(), m == null ? List.of() : m.sectorCodes(),
                    k.getCreatedAt(), k.getCreatedBy(), k.getVersion(),
                    ApiKeyReminders.idle(shownStatus(k, now) == ShownStatus.ACTIVE, lastUsed.get(k.getId()), k.getCreatedAt(), now));
        }).toList();
    }
}
