package com.pointregister.apikey.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.factory.CrudService;
import com.pointregister.notification.application.NotificationService;
import com.pointregister.utils.AppTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * The API keys' daily job. It runs with no signed-in person: {@code api_key_orgs_with_work} (V94) names the
 * organisations with key log rows past {@link ApiKeyMeter#KEEP_DAYS} or a key to remind its owners of; each is then
 * worked on with that organisation bound, under row-level security:
 * <ul>
 *     <li>the request log and minute counts past 90 days are dropped (no longer on a request's path);</li>
 *     <li>those with {@code API_KEY_MANAGE} are told 14 and 3 days before a key expires (API_KEY_EXPIRING) and when it
 *     has expired (API_KEY_EXPIRED), each once ({@link ApiKeyReminders}).</li>
 * </ul>
 * Several API instances may run it: the deletes are idempotent and each notice is sent once.
 */
@Component
class ApiKeyJobs {
    private static final Logger log = LoggerFactory.getLogger(ApiKeyJobs.class);

    private final CrudService cs;
    private final AccessService access;
    private final NotificationService notices;
    private final TransactionTemplate tx;

    ApiKeyJobs(CrudService cs, AccessService access, NotificationService notices, PlatformTransactionManager tm) {
        this.cs = cs;
        this.access = access;
        this.notices = notices;
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Scheduled(cron = "0 15 6 * * *", zone = "Africa/Accra")
    void daily() {
        run(AppTime.now());
    }

    void run(OffsetDateTime now) {
        OffsetDateTime cutoff = now.minusDays(ApiKeyMeter.KEEP_DAYS);
        OffsetDateTime horizon = now.plus(ApiKeyReminders.FIRST_WARNING);
        List<UUID> orgs;
        try {
            orgs = SystemContext.run(() -> tx.execute(s -> cs.sql(
                            "SELECT api_key_orgs_with_work(CAST(:cutoff AS timestamptz), CAST(:since AS timestamptz), CAST(:horizon AS timestamptz))")
                    .param("cutoff", cutoff).param("since", now.minus(ApiKeyReminders.EXPIRED_NOTICE_WINDOW)).param("horizon", horizon)
                    .list(r -> (UUID) r.get(0))));
        } catch (RuntimeException e) {
            log.warn("API keys: could not list the organisations with work: {}", e.getClass().getSimpleName());
            return;
        }
        for (UUID org : orgs == null ? List.<UUID>of() : orgs) {
            try {
                inOrganisation(org, () -> {
                    clear(org, cutoff);
                    remind(org, now, horizon);
                    return null;
                });
            } catch (RuntimeException e) {
                log.warn("API keys: the daily job failed for an organisation: {}", e.getClass().getSimpleName());
            }
        }
    }

    private void clear(UUID org, OffsetDateTime cutoff) {
        cs.sql("DELETE FROM api_key_request WHERE organisation_id = :org AND created_at < :cutoff")
                .param("org", org).param("cutoff", cutoff).update();
        cs.sql("DELETE FROM api_key_usage WHERE organisation_id = :org AND minute < :cutoff")
                .param("org", org).param("cutoff", cutoff).update();
    }

    private void remind(UUID org, OffsetDateTime now, OffsetDateTime horizon) {
        var keys = cs.sql("""
                        SELECT id, name, prefix, expires_at FROM api_key
                        WHERE organisation_id = :org AND status = 'ACTIVE' AND deleted_at IS NULL
                          AND expires_at > :from AND expires_at <= :horizon""")
                .param("org", org).param("from", now.minus(ApiKeyReminders.EXPIRED_NOTICE_WINDOW)).param("horizon", horizon).rows();
        if (keys.isEmpty()) return;
        List<UUID> to = access.recipients(org, "API_KEY_MANAGE", List.of(), List.of(), List.of()).stream()
                .map(AccessService.Recipient::membershipId).toList();
        if (to.isEmpty()) return;
        for (var k : keys) {
            OffsetDateTime expiresAt = k.getOffsetDateTime("expires_at");
            ApiKeyReminders.Reminder r = ApiKeyReminders.due(expiresAt, now);
            if (r == null) continue;
            UUID id = (UUID) k.get("id");
            String name = k.getString("name");
            notices.publish(NotificationService.Event.of(ApiKeyReminders.type(r), org, to, ApiKeyReminders.title(r, name),
                            ApiKeyReminders.body(r, name, k.getString("prefix"), expiresAt))
                    .about("api_key", id, "/settings/api-keys/" + id).once(ApiKeyReminders.onceKey(id, r, expiresAt)));
        }
    }

    private <T> T inOrganisation(UUID org, java.util.function.Supplier<T> work) {
        return SystemContext.run(() -> tx.execute(s -> {
            TenantSession.bind(cs.getEm(), org, null);
            return work.get();
        }));
    }
}
