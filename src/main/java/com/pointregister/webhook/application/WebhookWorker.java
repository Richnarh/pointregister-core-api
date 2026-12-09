package com.pointregister.webhook.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.audit.application.AuditService;
import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.factory.CrudService;
import com.pointregister.identity.application.SecretBox;
import com.pointregister.notification.application.NotificationService;
import com.pointregister.utils.AppTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Sends the webhooks, every 10 seconds. It runs with no signed-in person: {@code webhook_orgs_with_work} (V92) names
 * the organisations with an event to fan out, a delivery due or old attempts to clear; each is then worked on with
 * that organisation bound, under row-level security:
 * <ol>
 *     <li>events of the outbox become deliveries to the endpoints that want them (event, branch, sector);</li>
 *     <li>due deliveries are claimed ({@code FOR UPDATE SKIP LOCKED}, then leased for 2 minutes, so several API
 *     instances never send one twice at once), sent together on virtual threads, and their results recorded;</li>
 *     <li>attempts and finished deliveries older than 30 days, and events fanned out a week ago, are cleared.</li>
 * </ol>
 * A failed try is retried on {@link WebhookRules#RETRIES}; an endpoint that has failed without a success for 3 days is
 * turned off and those who manage webhooks are told (WEBHOOK_DISABLED).
 */
@Component
class WebhookWorker {
    private static final Logger log = LoggerFactory.getLogger(WebhookWorker.class);
    static final int BATCH = 20;
    static final Duration LEASE = Duration.ofMinutes(2);
    static final Duration KEEP = Duration.ofDays(30);

    private final CrudService cs;
    private final WebhookSender sender;
    private final SecretBox secrets;
    private final AccessService access;
    private final NotificationService notices;
    private final AuditService audit;
    private final TransactionTemplate tx;

    WebhookWorker(CrudService cs, WebhookSender sender, SecretBox secrets, AccessService access, NotificationService notices,
                  AuditService audit, PlatformTransactionManager tm) {
        this.cs = cs;
        this.sender = sender;
        this.secrets = secrets;
        this.access = access;
        this.notices = notices;
        this.audit = audit;
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** One claimed delivery, with what sending it needs. */
    record Due(UUID id, UUID endpointId, UUID eventId, String eventType, String payload, int attempts, String url, String secret,
               String previousSecret) {
    }

    /** Organisations worked on at once. */
    static final int PARALLEL = 8;

    private final java.util.concurrent.atomic.AtomicBoolean running = new java.util.concurrent.atomic.AtomicBoolean();
    private volatile java.time.Instant lastClear = java.time.Instant.EPOCH;

    /**
     * Hands the tick to its own virtual thread and returns at once: the shared scheduler thread (every other job's) never
     * waits on a receiver. A tick still running when the next is due makes that one skip.
     */
    @Scheduled(fixedDelayString = "PT10S", initialDelayString = "PT1M")
    void schedule() {
        if (!running.compareAndSet(false, true)) return;
        Thread.ofVirtual().name("webhooks").start(() -> {
            try {
                run();
            } finally {
                running.set(false);
            }
        });
    }

    void run() {
        // old attempts and deliveries are cleared once an hour
        boolean clearNow = java.time.Instant.now().isAfter(lastClear.plus(Duration.ofHours(1)));
        OffsetDateTime cutoff = clearNow ? AppTime.now().minus(KEEP) : null;
        List<UUID> orgs;
        try {
            orgs = SystemContext.run(() -> tx.execute(s -> cs.sql("SELECT webhook_orgs_with_work(CAST(:cutoff AS timestamptz))")
                    .param("cutoff", cutoff).list(r -> (UUID) r.get(0))));
        } catch (RuntimeException e) {
            log.warn("Webhooks: could not list the organisations with work: {}", e.getClass().getSimpleName());
            return;
        }
        if (clearNow) lastClear = java.time.Instant.now();
        java.util.concurrent.Semaphore slots = new java.util.concurrent.Semaphore(PARALLEL);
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

    /** Events not yet fanned out become a delivery to each endpoint that wants them. Returns how many events. */
    int fanOut(UUID org) {
        Integer n = inOrganisation(org, () -> {
            List<UUID> events = cs.sql("""
                            SELECT id FROM webhook_outbox WHERE organisation_id = :org AND dispatched_at IS NULL
                            ORDER BY created_at, id LIMIT 500 FOR UPDATE SKIP LOCKED""").param("org", org).list(r -> (UUID) r.get(0));
            if (events.isEmpty()) return 0;
            // an endpoint filtering on branches takes the events of those branches and the branches below them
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
                            ON CONFLICT (endpoint_id, event_id) DO NOTHING""").param("events", events).update();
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
     * Due deliveries of endpoints that are on (and test events, whatever the endpoint's state), leased so no other
     * instance takes them while they are sent.
     */
    List<Due> claim(UUID org) {
        return inOrganisation(org, () -> {
            List<UUID> ids = cs.sql("""
                            SELECT d.id FROM webhook_delivery d JOIN webhook_endpoint e ON e.id = d.endpoint_id
                            WHERE d.organisation_id = :org AND d.status = 'PENDING' AND d.next_attempt_at <= now() AND e.deleted_at IS NULL
                              AND (e.status = 'ACTIVE' OR d.event_type = 'webhook.test')
                            ORDER BY d.next_attempt_at, d.id LIMIT :n FOR UPDATE OF d SKIP LOCKED""")
                    .param("org", org).param("n", BATCH).list(r -> (UUID) r.get(0));
            if (ids.isEmpty()) return List.<Due>of();
            cs.sql("UPDATE webhook_delivery SET next_attempt_at = :lease WHERE id IN (:ids)")
                    .param("lease", AppTime.now().plus(LEASE)).param("ids", ids).update();
            OffsetDateTime now = AppTime.now();
            return cs.sql("""
                            SELECT d.id, d.endpoint_id, d.event_id, d.event_type, CAST(d.payload AS text) AS payload, d.attempts, e.url,
                                   e.secret_encrypted, e.previous_secret, e.previous_expires_at
                            FROM webhook_delivery d JOIN webhook_endpoint e ON e.id = d.endpoint_id
                            WHERE d.id IN (:ids) ORDER BY d.next_attempt_at, d.id""").param("ids", ids)
                    .list(r -> {
                        OffsetDateTime until = r.getOffsetDateTime("previous_expires_at");
                        byte[] previous = until != null && until.isAfter(now) ? (byte[]) r.get("previous_secret") : null;
                        return new Due((UUID) r.get("id"), (UUID) r.get("endpoint_id"), (UUID) r.get("event_id"), r.getString("event_type"),
                                r.getString("payload"), r.intValue("attempts"), r.getString("url"),
                                secrets.decrypt((byte[]) r.get("secret_encrypted")), previous == null ? null : secrets.decrypt(previous));
                    });
        });
    }

    /** Sends a batch together, each on a virtual thread; the results in the batch's order. */
    List<WebhookSender.Result> send(List<Due> due) {
        List<WebhookSender.Result> out = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<WebhookSender.Result>> futures = new ArrayList<>();
            for (Due d : due) {
                futures.add(pool.submit(() -> {
                    long t = AppTime.now().toEpochSecond();
                    String signature = WebhookRules.signatureHeader(d.secret(), d.previousSecret(), t, d.payload());
                    return sender.send(d.url(), d.payload(), d.eventType(), d.eventId().toString(), signature);
                }));
            }
            for (Future<WebhookSender.Result> f : futures) {
                try {
                    // the sender keeps to its own 10 seconds; this is a backstop
                    out.add(f.get(30, java.util.concurrent.TimeUnit.SECONDS));
                } catch (Exception e) {
                    f.cancel(true);
                    out.add(new WebhookSender.Result(null, null, 0, "The try could not be made."));
                }
            }
        }
        return out;
    }

    /**
     * Logs the try and moves the delivery on: a 2xx succeeds; otherwise it waits for its next try, or fails when none
     * is left. The endpoint's health follows (test events leave it alone); 3 days of failures turn it off.
     */
    void record(UUID org, Due d, WebhookSender.Result r, OffsetDateTime now) {
        cs.sql("""
                        INSERT INTO webhook_attempt (id, organisation_id, delivery_id, attempted_at, status_code, duration_ms, response_body, error,
                                                     created_at, created_by)
                        VALUES (gen_random_uuid(), :org, :delivery, :at, :status, :ms, :body, :error, :at, 'webhooks')""")
                .param("org", org).param("delivery", d.id()).param("at", now).param("status", r.status()).param("ms", r.durationMs())
                .param("body", r.body()).param("error", r.error()).update();
        boolean test = WebhookRules.TEST.equals(d.eventType());
        if (r.ok()) {
            cs.sql("""
                            UPDATE webhook_delivery SET status = 'SUCCEEDED', attempts = attempts + 1, delivered_at = :at, next_attempt_at = NULL,
                                last_status_code = :status, last_error = NULL, version = version + 1, updated_at = :at
                            WHERE id = :id AND status = 'PENDING'""").param("at", now).param("status", r.status()).param("id", d.id()).update();
            if (!test) {
                cs.sql("UPDATE webhook_endpoint SET last_success_at = :at, failing_since = NULL WHERE id = :id")
                        .param("at", now).param("id", d.endpointId()).update();
            }
            return;
        }
        int attempts = d.attempts() + 1;
        OffsetDateTime next = WebhookRules.nextAttempt(attempts, now);
        String error = r.error() != null ? r.error() : "The endpoint answered " + r.status() + ".";
        cs.sql("""
                        UPDATE webhook_delivery SET status = :state, attempts = :attempts, next_attempt_at = :next, last_status_code = :status,
                            last_error = :error, version = version + 1, updated_at = :at
                        WHERE id = :id AND status = 'PENDING'""")
                .param("state", next == null ? "FAILED" : "PENDING").param("attempts", attempts).param("next", next)
                .param("status", r.status()).param("error", WebhookRules.error(error)).param("at", now).param("id", d.id()).update();
        if (test) return;
        var health = cs.sql("""
                        UPDATE webhook_endpoint SET last_failure_at = :at, failing_since = coalesce(failing_since, :at)
                        WHERE id = :id RETURNING failing_since, status, url""").param("at", now).param("id", d.endpointId()).rows();
        if (health.isEmpty()) return;
        OffsetDateTime since = health.getFirst().getOffsetDateTime("failing_since");
        if (!"ACTIVE".equals(health.getFirst().getString("status")) || !WebhookRules.failedTooLong(since, now)) return;
        int off = cs.sql("""
                        UPDATE webhook_endpoint SET status = 'DISABLED', disabled_reason = 'FAILING', disabled_at = :at, version = version + 1,
                            updated_at = :at, updated_by = 'webhooks'
                        WHERE id = :id AND status = 'ACTIVE'""").param("at", now).param("id", d.endpointId()).update();
        if (off == 0) return;
        String url = health.getFirst().getString("url");
        audit.record(org, null, "WEBHOOK_DISABLED", "webhook_endpoint", d.endpointId(), Map.of("url", url, "reason", "FAILING",
                "failingSince", since.toString()));
        List<UUID> to = access.recipients(org, "WEBHOOK_MANAGE", List.of(), List.of(), List.of()).stream()
                .map(AccessService.Recipient::membershipId).toList();
        if (to.isEmpty()) return;
        notices.publish(NotificationService.Event.of("WEBHOOK_DISABLED", org, to, "Webhook endpoint turned off",
                        "Every delivery to " + url + " has failed since " + since.toLocalDate() + ", so the endpoint was turned off. "
                                + "Fix the receiver, then turn the endpoint back on: what waits is sent again.")
                .about("webhook_endpoint", d.endpointId(), "/settings/webhooks/" + d.endpointId()).once("WEBHOOK_DISABLED:" + d.endpointId() + ":" + since));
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
