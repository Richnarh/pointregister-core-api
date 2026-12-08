package com.pointregister.apikey.application;

import com.pointregister.factory.CrudService;
import com.pointregister.utils.JavaUtils;
import com.pointregister.utils.RequestContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

/**
 * Counts and logs what keys do. Each request with a key adds one to its minute in {@code api_key_usage} (one upsert,
 * shared by every API instance): that count is the rate limit, and the same rows give daily usage. After the response,
 * the request is written to {@code api_key_request}. Each runs in its own transaction, bound to the key's organisation
 * from the request's context (row-level security applies).
 */
@Component
public class ApiKeyMeter {
    /** How long the request log and the minute counts are kept. */
    static final int KEEP_DAYS = 90;

    private final CrudService cs;
    private final TransactionTemplate own;

    public ApiKeyMeter(CrudService cs, PlatformTransactionManager tm) {
        this.cs = cs;
        this.own = new TransactionTemplate(tm);
        this.own.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** The minute a request counts in. */
    public static OffsetDateTime minuteOf(Instant at) {
        return at.truncatedTo(ChronoUnit.MINUTES).atOffset(ZoneOffset.UTC);
    }

    /**
     * Counts this request in its minute and answers the minute's count so far (this one included). On the minute's
     * first request it also notes the key's last use and drops the organisation's key log and counts past
     * {@link #KEEP_DAYS}, those of revoked and idle keys included: no background job could, since row-level security
     * shows a job no organisation's rows.
     */
    public int count(RequestContext ctx, Instant at) {
        OffsetDateTime minute = minuteOf(at);
        Integer n = own.execute(s -> {
            Integer count = cs.sql("""
                            INSERT INTO api_key_usage (id, organisation_id, api_key_id, minute, requests, errors, created_at)
                            VALUES (:id, :org, :key, :minute, 1, 0, now())
                            ON CONFLICT (api_key_id, minute) DO UPDATE SET requests = api_key_usage.requests + 1
                            RETURNING requests""")
                    .param("id", JavaUtils.genId()).param("org", ctx.organisationId())
                    .param("key", ctx.apiKey().id()).param("minute", minute)
                    .scalar(Integer.class);
            if (count != null && count == 1) {
                cs.sql("UPDATE api_key SET last_used_at = :at WHERE id = :key")
                        .param("at", at.atOffset(ZoneOffset.UTC)).param("key", ctx.apiKey().id()).update();
                OffsetDateTime before = minute.minusDays(KEEP_DAYS);
                cs.sql("DELETE FROM api_key_request WHERE organisation_id = :org AND created_at < :before")
                        .param("org", ctx.organisationId()).param("before", before).update();
                cs.sql("DELETE FROM api_key_usage WHERE organisation_id = :org AND minute < :before")
                        .param("org", ctx.organisationId()).param("before", before).update();
            }
            return count;
        });
        return n == null ? 1 : n;
    }

    /** One request made with a key, after its response. An error (4xx, 5xx) also counts in the minute's errors. */
    public record Logged(String method, String route, String path, int status, long durationMs, String ip, String requestId) {
    }

    public void log(RequestContext ctx, Instant at, Logged r) {
        own.executeWithoutResult(s -> {
            cs.sql("""
                            INSERT INTO api_key_request (id, organisation_id, api_key_id, method, route, path, status, duration_ms,
                                                         ip, request_id, created_at)
                            VALUES (:id, :org, :key, :method, :route, :path, :status, :ms, :ip, :rid, :at)""")
                    .param("id", JavaUtils.genId()).param("org", ctx.organisationId()).param("key", ctx.apiKey().id())
                    .param("method", cut(r.method(), 10)).param("route", cut(r.route(), 300)).param("path", cut(r.path(), 500))
                    .param("status", Math.clamp(r.status(), 100, 599)).param("ms", (int) Math.clamp(r.durationMs(), 0, Integer.MAX_VALUE))
                    .param("ip", cut(r.ip(), 64)).param("rid", cut(r.requestId(), 100))
                    .param("at", at.atOffset(ZoneOffset.UTC))
                    .update();
            if (r.status() >= 400) {
                cs.sql("""
                                INSERT INTO api_key_usage (id, organisation_id, api_key_id, minute, requests, errors, created_at)
                                VALUES (:id, :org, :key, :minute, 0, 1, now())
                                ON CONFLICT (api_key_id, minute) DO UPDATE SET errors = api_key_usage.errors + 1""")
                        .param("id", JavaUtils.genId()).param("org", ctx.organisationId())
                        .param("key", ctx.apiKey().id()).param("minute", minuteOf(at))
                        .update();
            }
        });
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
