package com.pointregister.webhook.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.audit.application.AuditService;
import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.factory.CrudService;
import com.pointregister.identity.application.SecretBox;
import com.pointregister.notification.application.NotificationService;
import com.pointregister.utils.AppTime;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Sends the webhooks, every 10 seconds. It runs with no signed-in person: {@code webhook_orgs_with_work} (V92) names
 * the organisations with an event to fan out, a delivery due or old attempts to clear; each is then worked on with
 * that organisation bound, under row-level security:
 * <ol>
 *     <li>events of the outbox become deliveries to the endpoints that want them (event, branch, sector, and imported
 *     assets only where the endpoint takes them);</li>
 *     <li>due deliveries are claimed ({@code FOR UPDATE SKIP LOCKED}, then leased for 2 minutes, so several API
 *     instances never send one twice at once), sent together on virtual threads with at most the endpoint's
 *     {@code max_concurrency} open to one endpoint, and their results recorded;</li>
 *     <li>attempts and finished deliveries older than 30 days, and events fanned out a week ago, are cleared.</li>
 * </ol>
 * What the receiver answers decides what follows: a 2xx succeeds; 410 fails the delivery and turns the endpoint off
 * (GONE); 429 or 503 with Retry-After waits as asked without using a try (5 times at most); anything else follows
 * {@link WebhookRules#RETRIES}. An endpoint that has failed without a success for 3 days (FAILING), or answered only
 * client errors for 24 hours (CLIENT_ERRORS), is turned off; those who manage webhooks are told (WEBHOOK_DISABLED).
 */
@Component
class WebhookWorker {
    private static final Logger log = LoggerFactory.getLogger(WebhookWorker.class);
    static final int BATCH = 20;
    static final Duration LEASE = Duration.ofMinutes(2);
    static final Duration KEEP = Duration.ofDays(30);
    /** A batch claims at most this many rounds of an endpoint's cap, so its sends end well within the lease. */
    static final int ROUNDS = 3;

    private final CrudService cs;
    private final WebhookSender sender;
    private final SecretBox secrets;
    private final AccessService access;
    private final NotificationService notices;
    private final AuditService audit;
    private final TransactionTemplate tx;
    private final MeterRegistry meters;
    private final Timer runTimer;
    private final AtomicLong pendingCount = new AtomicLong();
    private final AtomicLong oldestSeconds = new AtomicLong();

    WebhookWorker(CrudService cs, WebhookSender sender, SecretBox secrets, AccessService access, NotificationService notices,
                  AuditService audit, PlatformTransactionManager tm, MeterRegistry meters) {
        this.cs = cs;
        this.sender = sender;
        this.secrets = secrets;
        this.access = access;
        this.notices = notices;
        this.audit = audit;
        this.tx = tm == null ? null : new TransactionTemplate(tm);
        if (this.tx != null) this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.meters = meters;
        Gauge.builder("webhooks.pending.count", pendingCount, AtomicLong::get)
                .description("Deliveries waiting to be sent, to endpoints that are on").register(meters);
        Gauge.builder("webhooks.pending.oldest.seconds", oldestSeconds, AtomicLong::get)
                .description("How late the most overdue delivery is").register(meters);
        this.runTimer = Timer.builder("webhooks.worker.run").description("One run of the webhook worker").register(meters);
    }

    /** One claimed delivery, with what sending it needs. */
    record Due(UUID id, UUID endpointId, UUID eventId, String eventType, String payload, int attempts, int deferrals, String url,
               String secret, String previousSecret, int maxConcurrency) {
    }

    /** Organisations worked on at once. */
    static final int PARALLEL = 8;

    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Instant lastClear = Instant.EPOCH;

    /**
     * Hands the tick to its own virtual thread and returns at once: the shared scheduler thread (every other job's) never
     * waits on a receiver. A tick still running when the next is due makes that one skip.
     */
    @Scheduled(fixedDelayString = "PT10S", initialDelayString = "PT1M")
    void schedule() {
        if (!running.compareAndSet(false, true)) return;
        Thread.ofVirtual().name("webhooks").start(() -> {
            try {
                runTimer.record(this::run);
            } finally {
                running.set(false);
            }
        });
    }

    void run() {
        stats();
        // old attempts and deliveries are cleared once an hour
        boolean clearNow = Instant.now().isAfter(lastClear.plus(Duration.ofHours(1)));
        OffsetDateTime cutoff = clearNow ? AppTime.now().minus(KEEP) : null;
        List<UUID> orgs;
        try {
            orgs = SystemContext.run(() -> tx.execute(s -> cs.sql("SELECT webhook_orgs_with_work(CAST(:cutoff AS timestamptz))")
                    .param("cutoff", cutoff).list(r -> (UUID) r.get(0))));
        } catch (RuntimeException e) {
            log.warn("Webhooks: could not list the organisations with work: {}", e.getClass().getSimpleName());
            return;
        }
        if (clearNow) lastClear = Instant.now();
        Semaphore slots = new Semaphore(PARALLEL);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (UUID org : orgs == null ? List.<UUID>of() : orgs) {
                slots.acquireUninterruptibly();
                pool.submit(() -> {
                    try {
                        fanOut(org);
                        deliver(org);
                        if (cutoff != null) clear(org, cutoff);
                    } catch (RuntimeException e) {
                        log.warn("Webhooks failed for an organisation: {}", e.getClass().getSimpleName());
                    } finally {
                        slots.release();
                    }
                });
            }
        }
    }

    /** The gauges: deliveries waiting (to endpoints that are on) and how late the most overdue one is, across organisations. */
    void stats() {
        try {
            var row = SystemContext.run(() -> tx.execute(s -> cs.sql("SELECT pending, oldest_due FROM webhook_pending_stats()").rows()));
            if (row == null || row.isEmpty()) return;
            pendingCount.set(row.getFirst().longValue("pending"));
            OffsetDateTime oldest = row.getFirst().getOffsetDateTime("oldest_due");
            oldestSeconds.set(oldest == null ? 0 : Math.max(0, Duration.between(oldest, AppTime.now()).toSeconds()));
        } catch (RuntimeException e) {
            log.warn("Webhooks: could not read the pending statistics: {}", e.getClass().getSimpleName());
        }
    }

    /** Events not yet fanned out become a delivery to each endpoint that wants them. Returns how many events. */
    int fanOut(UUID org) {
        Integer n = inOrganisation(org, () -> {
            List<UUID> events = cs.sql("""
                            SELECT id FROM webhook_outbox WHERE organisation_id = :org AND dispatched_at IS NULL
                            ORDER BY created_at, id LIMIT 500 FOR UPDATE SKIP LOCKED""").param("org", org).list(r -> (UUID) r.get(0));
            if (events.isEmpty()) return 0;
            // an endpoint filtering on branches takes the events of those branches and the branches below them; an
            // asset registered by an import goes only to endpoints that take imported assets (import.completed says it)
            cs.sql("""
                            INSERT INTO webhook_delivery (id, organisation_id, endpoint_id, event_id, event_type, payload, status, attempts,
                                                          next_attempt_at, created_at, created_by)
                            SELECT gen_random_uuid(), o.organisation_id, e.id, o.id, o.event_type, o.payload, 'PENDING', 0, now(), now(), 'webhooks'
                            FROM webhook_outbox o
                            JOIN webhook_endpoint e ON e.organisation_id = o.organisation_id AND e.deleted_at IS NULL AND e.status = 'ACTIVE'
                                 AND o.event_type = ANY (e.events)
                            WHERE o.id IN (:events)
                              AND (cardinality(e.branch_ids) = 0 OR EXISTS (
                                    SELECT 1 FROM branch eb JOIN branch ob ON ob.id = o.branch_id
                                    WHERE eb.id = ANY (e.branch_ids) AND ob.path <@ eb.path))
                              AND (cardinality(e.sector_codes) = 0 OR o.sector_code = ANY (e.sector_codes))
                              AND (e.include_imported_assets OR o.source IS DISTINCT FROM 'IMPORT' OR o.event_type <> 'asset.created')
                            ON CONFLICT (endpoint_id, event_id) WHERE redelivery_of IS NULL DO NOTHING""").param("events", events).update();
            cs.sql("UPDATE webhook_outbox SET dispatched_at = now(), version = version + 1 WHERE id IN (:events)")
                    .param("events", events).update();
            return events.size();
        });
        return n == null ? 0 : n;
    }

    /** Claims, sends and records the organisation's due deliveries, a batch at a time (5 batches a run at most). */
    void deliver(UUID org) {
        for (int round = 0; round < 5; round++) {
            List<Due> due = claim(org);
            if (due == null || due.isEmpty()) return;
            List<WebhookSender.Result> results = send(due);
            for (int i = 0; i < due.size(); i++) {
                Due d = due.get(i);
                WebhookSender.Result r = results.get(i);
                try {
                    inOrganisation(org, () -> {
                        record(org, d, r, AppTime.now());
                        return null;
                    });
                } catch (RuntimeException e) {
                    log.warn("Webhooks: could not record a delivery: {}", e.getClass().getSimpleName());
                }
            }
            if (due.size() < BATCH) return;
        }
    }

    /**
     * Due deliveries of endpoints that are on (and test events, whatever the endpoint's state), at most
     * {@link #ROUNDS} times the endpoint's cap of each, leased so no other instance takes them while they are sent.
     */
    List<Due> claim(UUID org) {
        return inOrganisation(org, () -> {
            List<UUID> ids = cs.sql("""
                            SELECT d.id FROM webhook_delivery d
                            WHERE d.id IN (
                                SELECT c.id FROM (
                                    SELECT d2.id, d2.next_attempt_at, e.max_concurrency,
                                           row_number() OVER (PARTITION BY d2.endpoint_id ORDER BY d2.next_attempt_at, d2.id) AS rn
                                    FROM webhook_delivery d2 JOIN webhook_endpoint e ON e.id = d2.endpoint_id
                                    WHERE d2.organisation_id = :org AND d2.status = 'PENDING' AND d2.next_attempt_at <= now()
                                      AND e.deleted_at IS NULL AND (e.status = 'ACTIVE' OR d2.event_type = 'webhook.test')) c
                                WHERE c.rn <= c.max_concurrency * :rounds
                                ORDER BY c.next_attempt_at, c.id LIMIT :n)
                              AND d.status = 'PENDING' AND d.next_attempt_at <= now()
                            FOR UPDATE SKIP LOCKED""")
                    .param("org", org).param("rounds", ROUNDS).param("n", BATCH).list(r -> (UUID) r.get(0));
            if (ids.isEmpty()) return List.<Due>of();
            cs.sql("UPDATE webhook_delivery SET next_attempt_at = :lease WHERE id IN (:ids)")
                    .param("lease", AppTime.now().plus(LEASE)).param("ids", ids).update();
            OffsetDateTime now = AppTime.now();
            return cs.sql("""
                            SELECT d.id, d.endpoint_id, d.event_id, d.event_type, CAST(d.payload AS text) AS payload, d.attempts, d.deferrals,
                                   e.url, e.secret_encrypted, e.previous_secret, e.previous_expires_at, e.max_concurrency
                            FROM webhook_delivery d JOIN webhook_endpoint e ON e.id = d.endpoint_id
                            WHERE d.id IN (:ids) ORDER BY d.next_attempt_at, d.id""").param("ids", ids)
                    .list(r -> {
                        OffsetDateTime until = r.getOffsetDateTime("previous_expires_at");
                        byte[] previous = until != null && until.isAfter(now) ? (byte[]) r.get("previous_secret") : null;
                        return new Due((UUID) r.get("id"), (UUID) r.get("endpoint_id"), (UUID) r.get("event_id"), r.getString("event_type"),
                                r.getString("payload"), r.intValue("attempts"), r.intValue("deferrals"), r.getString("url"),
                                secrets.decrypt((byte[]) r.get("secret_encrypted")), previous == null ? null : secrets.decrypt(previous),
                                r.intValue("max_concurrency"));
                    });
        });
    }

    /** The cap of one endpoint, kept to 1 to 10. */
    static int cap(int maxConcurrency) {
        return Math.max(1, Math.min(10, maxConcurrency));
    }

    /**
     * Sends a batch together, each on a virtual thread, with at most the endpoint's cap open to one endpoint at once
     * (the rest of that endpoint's wait their turn); the results in the batch's order.
     */
    List<WebhookSender.Result> send(List<Due> due) {
        Map<UUID, Semaphore> gates = new HashMap<>();
        Map<UUID, Integer> perEndpoint = new HashMap<>();
        for (Due d : due) {
            gates.computeIfAbsent(d.endpointId(), k -> new Semaphore(cap(d.maxConcurrency())));
            perEndpoint.merge(d.endpointId(), 1, Integer::sum);
        }
        // the sender keeps to its own 10 seconds a try; this backstop allows for an endpoint's tries taking turns
        int turns = 1;
        for (Due d : due) turns = Math.max(turns, (perEndpoint.get(d.endpointId()) + cap(d.maxConcurrency()) - 1) / cap(d.maxConcurrency()));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(turns * WebhookSender.TIMEOUT.toSeconds() + 20);
        List<WebhookSender.Result> out = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<WebhookSender.Result>> futures = new ArrayList<>();
            for (Due d : due) {
                Semaphore gate = gates.get(d.endpointId());
                futures.add(pool.submit(() -> {
                    gate.acquire();
                    try {
                        long t = AppTime.now().toEpochSecond();
                        String signature = WebhookRules.signatureHeader(d.secret(), d.previousSecret(), t, d.payload());
                        return sender.send(d.url(), d.payload(), d.eventType(), d.eventId().toString(), signature);
                    } finally {
                        gate.release();
                    }
                }));
            }
            for (Future<WebhookSender.Result> f : futures) {
                try {
                    out.add(f.get(Math.max(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
                } catch (Exception e) {
                    f.cancel(true);
                    out.add(new WebhookSender.Result(null, null, 0, "The try could not be made."));
                }
            }
        }
        return out;
    }

    /**
     * Logs the try and moves the delivery on (see the class comment), then the endpoint's health (test events leave
     * it alone).
     */
    void record(UUID org, Due d, WebhookSender.Result r, OffsetDateTime now) {
        boolean test = WebhookRules.TEST.equals(d.eventType());
        boolean gone = !r.ok() && r.status() != null && r.status() == WebhookRules.GONE;
        Duration wait = r.ok() || gone ? null : WebhookRules.deferral(r.status(), r.retryAfter(), d.deferrals(), now);
        String error = r.ok() ? null
                : wait != null ? "The endpoint answered " + r.status() + " and asked to wait " + wait.toSeconds() + " s (Retry-After)."
                : gone ? "The endpoint answered 410 Gone."
                : r.error() != null ? r.error() : "The endpoint answered " + r.status() + ".";
        cs.sql("""
                        INSERT INTO webhook_attempt (id, organisation_id, delivery_id, attempted_at, status_code, duration_ms, response_body, error,
                                                     created_at, created_by)
                        VALUES (gen_random_uuid(), :org, :delivery, :at, :status, :ms, :body, :error, :at, 'webhooks')""")
                .param("org", org).param("delivery", d.id()).param("at", now).param("status", r.status()).param("ms", r.durationMs())
                .param("body", r.body()).param("error", WebhookRules.error(error)).update();
        if (r.ok()) {
            cs.sql("""
                            UPDATE webhook_delivery SET status = 'SUCCEEDED', attempts = attempts + 1, delivered_at = :at, next_attempt_at = NULL,
                                last_status_code = :status, last_error = NULL, version = version + 1, updated_at = :at
                            WHERE id = :id AND status = 'PENDING'""").param("at", now).param("status", r.status()).param("id", d.id()).update();
            if (!test) {
                cs.sql("UPDATE webhook_endpoint SET last_success_at = :at, failing_since = NULL, client_errors_since = NULL WHERE id = :id")
                        .param("at", now).param("id", d.endpointId()).update();
            }
            outcome("success");
            return;
        }
        if (wait != null) {
            // the receiver asked to wait: no try is used
            cs.sql("""
                            UPDATE webhook_delivery SET deferrals = deferrals + 1, next_attempt_at = :next, last_status_code = :status,
                                last_error = :error, version = version + 1, updated_at = :at
                            WHERE id = :id AND status = 'PENDING'""")
                    .param("next", now.plus(wait)).param("status", r.status()).param("error", WebhookRules.error(error)).param("at", now)
                    .param("id", d.id()).update();
            outcome("deferred");
        } else {
            int attempts = d.attempts() + 1;
            OffsetDateTime next = gone ? null : WebhookRules.nextAttempt(attempts, now);
            cs.sql("""
                            UPDATE webhook_delivery SET status = :state, attempts = :attempts, next_attempt_at = :next, last_status_code = :status,
                                last_error = :error, version = version + 1, updated_at = :at
                            WHERE id = :id AND status = 'PENDING'""")
                    .param("state", next == null ? "FAILED" : "PENDING").param("attempts", attempts).param("next", next)
                    .param("status", r.status()).param("error", WebhookRules.error(error)).param("at", now).param("id", d.id()).update();
            outcome(gone ? "gone" : next == null ? "failed" : "retry");
        }
        if (test) return;
        var health = cs.sql("""
                        UPDATE webhook_endpoint SET last_failure_at = :at, failing_since = coalesce(failing_since, :at),
                            client_errors_since = CASE WHEN CAST(:client AS boolean) THEN coalesce(client_errors_since, :at) END
                        WHERE id = :id RETURNING failing_since, client_errors_since, status, url""")
                .param("at", now).param("client", WebhookRules.clientError(r.status())).param("id", d.endpointId()).rows();
        if (health.isEmpty() || !"ACTIVE".equals(health.getFirst().getString("status"))) return;
        String url = health.getFirst().getString("url");
        OffsetDateTime since = health.getFirst().getOffsetDateTime("failing_since");
        OffsetDateTime clientSince = health.getFirst().getOffsetDateTime("client_errors_since");
        if (gone) {
            turnOff(org, d.endpointId(), url, "GONE", now, "Webhook endpoint gone",
                    url + " answered 410 Gone, which says the receiver no longer exists, so the endpoint was turned off at once. "
                            + "If the receiver is back, turn the endpoint on again.");
        } else if (WebhookRules.failedTooLong(since, now)) {
            turnOff(org, d.endpointId(), url, "FAILING", since, "Webhook endpoint turned off",
                    "Every delivery to " + url + " has failed since " + since.toLocalDate() + ", so the endpoint was turned off. "
                            + "Fix the receiver, then turn the endpoint back on: what waits is sent again.");
        } else if (WebhookRules.clientErrorsTooLong(clientSince, now)) {
            turnOff(org, d.endpointId(), url, "CLIENT_ERRORS", clientSince, "Webhook endpoint turned off",
                    url + " has refused every delivery since " + clientSince.toLocalDate() + " (last answer " + r.status() + "), "
                            + "so the endpoint was turned off. Check its address and authentication, then turn it back on.");
        }
    }

    /** Turns the endpoint off for {@code reason}, records it, and tells those who manage webhooks (once per reason and time). */
    private void turnOff(UUID org, UUID endpointId, String url, String reason, OffsetDateTime since, String title, String body) {
        OffsetDateTime now = AppTime.now();
        int off = cs.sql("""
                        UPDATE webhook_endpoint SET status = 'DISABLED', disabled_reason = :reason, disabled_at = :at, version = version + 1,
                            updated_at = :at, updated_by = 'webhooks'
                        WHERE id = :id AND status = 'ACTIVE'""").param("reason", reason).param("at", now).param("id", endpointId).update();
        if (off == 0) return;
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("url", url);
        detail.put("reason", reason);
        detail.put("since", since.toString());
        audit.record(org, null, "WEBHOOK_DISABLED", "webhook_endpoint", endpointId, detail);
        List<UUID> to = access.recipients(org, "WEBHOOK_MANAGE", List.of(), List.of(), List.of()).stream()
                .map(AccessService.Recipient::membershipId).toList();
        if (to.isEmpty()) return;
        notices.publish(NotificationService.Event.of("WEBHOOK_DISABLED", org, to, title, body)
                .about("webhook_endpoint", endpointId, "/settings/webhooks/" + endpointId)
                .once("WEBHOOK_DISABLED:" + endpointId + ":" + reason + ":" + since));
    }

    private void outcome(String outcome) {
        Counter.builder("webhooks.delivery.result").tag("outcome", outcome).description("Webhook tries by outcome")
                .register(meters).increment();
    }

    /** Attempts and finished deliveries older than {@code cutoff}, and events fanned out over a week ago. */
    void clear(UUID org, OffsetDateTime cutoff) {
        inOrganisation(org, () -> {
            cs.sql("DELETE FROM webhook_attempt WHERE organisation_id = :org AND attempted_at < :cutoff")
                    .param("org", org).param("cutoff", cutoff).update();
            cs.sql("DELETE FROM webhook_delivery WHERE organisation_id = :org AND status <> 'PENDING' AND created_at < :cutoff")
                    .param("org", org).param("cutoff", cutoff).update();
            cs.sql("DELETE FROM webhook_outbox WHERE organisation_id = :org AND dispatched_at < :week")
                    .param("org", org).param("week", AppTime.now().minusDays(7)).update();
            return null;
        });
    }

    private <T> T inOrganisation(UUID org, java.util.function.Supplier<T> work) {
        return SystemContext.run(() -> tx.execute(s -> {
            TenantSession.bind(cs.getEm(), org, null);
            return work.get();
        }));
    }
}
