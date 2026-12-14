package com.pointregister.privacy.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.factory.CrudService;
import com.pointregister.notification.Mailer;
import com.pointregister.notification.application.NotificationService;
import com.pointregister.privacy.application.LegalRules.Doc;
import com.pointregister.storage.Uploads;
import com.pointregister.utils.AppTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * The privacy daily job, with no signed-in person. Each part runs in its own transaction, so one failing leaves the
 * others to run; several API instances may run it (deletes are idempotent, each notice is sent once).
 * <ul>
 *   <li>Data requests: those who handle them are told 7 and 2 days before one is due, and once it is overdue; closed
 *   ones are deleted 3 years after closing. The privacy mailbox gets the same reminders for account requests.</li>
 *   <li>Retention (the schedule the terms summarise): sessions and their addresses after 12 months; data exports when they
 *   expire (7 days); acceptances of an erased account 6 years after it was erased.</li>
 *   <li>A coming change to the terms or the data processing agreement that must be accepted: every organisation's owners
 *   are told once, when it is announced (at least 30 days ahead).</li>
 * </ul>
 * Not here yet: deleting whole organisations (a closed subscription past its export window, a sign-up never verified),
 * invoices after 6 years and support tickets after 2. They need the organisation-deletion work (docs/API-GAPS.md).
 */
@Component
class PrivacyJobs {
    private static final Logger log = LoggerFactory.getLogger(PrivacyJobs.class);
    static final Duration KEEP_SESSIONS = Duration.ofDays(365);
    static final Duration KEEP_ACCEPTANCES_AFTER_ERASURE = Duration.ofDays(6 * 365);

    private final CrudService cs;
    private final AccessService access;
    private final NotificationService notices;
    private final LegalDocuments documents;
    private final Uploads uploads;
    private final Mailer mailer;
    private final String inbox;
    private final TransactionTemplate tx;

    PrivacyJobs(CrudService cs, AccessService access, NotificationService notices, LegalDocuments documents, Uploads uploads, Mailer mailer,
                @Value("${pointregister.privacy.inbox:}") String inbox, PlatformTransactionManager tm) {
        this.cs = cs;
        this.access = access;
        this.notices = notices;
        this.documents = documents;
        this.uploads = uploads;
        this.mailer = mailer;
        this.inbox = inbox == null ? "" : inbox.trim();
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    @Scheduled(cron = "0 30 6 * * *", zone = "Africa/Accra")
    void daily() {
        run(AppTime.now());
    }

    void run(OffsetDateTime now) {
        step("data requests", () -> dataRequests(now));
        step("account requests", () -> accountRequests(now));
        step("exports", () -> exports(now));
        step("sessions", () -> system(() -> cs.sql("""
                        DELETE FROM refresh_token WHERE created_at < :cutoff AND (revoked_at IS NOT NULL OR expires_at < now())""")
                .param("cutoff", now.minus(KEEP_SESSIONS)).update()));
        step("acceptances", () -> system(() -> cs.sql("SELECT legal_acceptance_purge(CAST(:cutoff AS timestamptz))")
                .param("cutoff", now.minus(KEEP_ACCEPTANCES_AFTER_ERASURE)).scalar(Integer.class)));
        step("legal notices", () -> legalNotices(now.toLocalDate()));
    }

    // ---- data requests (per organisation)

    private void dataRequests(OffsetDateTime now) {
        List<UUID> orgs = system(() -> cs.sql(
                        "SELECT data_request_orgs_with_work(CAST(:horizon AS timestamptz), CAST(:cutoff AS timestamptz))")
                .param("horizon", now.plus(DataRequestRules.FIRST_REMINDER)).param("cutoff", now.minus(DataRequestRules.KEEP_CLOSED))
                .list(r -> (UUID) r.get(0)));
        for (UUID org : orgs == null ? List.<UUID>of() : orgs) {
            try {
                inOrganisation(org, () -> {
                    cs.sql("DELETE FROM data_request WHERE organisation_id = :org AND closed_at < :cutoff")
                            .param("org", org).param("cutoff", now.minus(DataRequestRules.KEEP_CLOSED)).update();
                    remind(org, now);
                    return null;
                });
            } catch (RuntimeException e) {
                log.warn("Privacy: data requests failed for an organisation: {}", e.getClass().getSimpleName());
            }
        }
    }

    private void remind(UUID org, OffsetDateTime now) {
        var due = cs.sql("""
                        SELECT r.id, r.type, r.requester_name, r.due_at, r.assigned_membership_id,
                               EXISTS (SELECT 1 FROM membership m WHERE m.id = r.assigned_membership_id AND m.status = 'ACTIVE') AS assignee_active
                        FROM data_request r
                        WHERE r.organisation_id = :org AND r.status IN ('OPEN', 'IN_PROGRESS') AND r.deleted_at IS NULL AND r.due_at <= :horizon""")
                .param("org", org).param("horizon", now.plus(DataRequestRules.FIRST_REMINDER)).rows();
        if (due.isEmpty()) return;
        List<UUID> managers = null;
        for (var r : due) {
            OffsetDateTime dueAt = r.getOffsetDateTime("due_at");
            DataRequestRules.Reminder reminder = DataRequestRules.due(dueAt, now);
            if (reminder == null) continue;
            UUID id = (UUID) r.get("id");
            List<UUID> to;
            if (r.get("assigned_membership_id") != null && r.bool("assignee_active") && reminder != DataRequestRules.Reminder.OVERDUE) {
                to = List.of((UUID) r.get("assigned_membership_id"));
            } else {
                if (managers == null) {
                    managers = access.recipients(org, "DATA_REQUEST_MANAGE", List.of(), List.of(), List.of()).stream()
                            .map(AccessService.Recipient::membershipId).toList();
                }
                to = managers;
            }
            if (to.isEmpty()) continue;
            notices.publish(NotificationService.Event.of(DataRequestRules.type(reminder), org, to, DataRequestRules.title(reminder),
                            DataRequestRules.body(reminder, r.getString("type"), r.getString("requester_name"), dueAt))
                    .about("data_request", id, "/settings/data-requests/" + id).once(DataRequestRules.onceKey(id, reminder, dueAt)));
        }
    }

    // ---- account requests (platform staff answer them)

    private void accountRequests(OffsetDateTime now) {
        system(() -> cs.sql("DELETE FROM account_request WHERE closed_at < :cutoff")
                .param("cutoff", now.minus(DataRequestRules.KEEP_CLOSED)).update());
        if (inbox.isEmpty()) return;
        for (DataRequestRules.Reminder reminder : DataRequestRules.Reminder.values()) {
            String column = switch (reminder) {
                case DUE_IN_7_DAYS -> "reminded_7_at";
                case DUE_IN_2_DAYS -> "reminded_2_at";
                case OVERDUE -> "reminded_late_at";
            };
            OffsetDateTime horizon = switch (reminder) {
                case DUE_IN_7_DAYS -> now.plus(DataRequestRules.FIRST_REMINDER);
                case DUE_IN_2_DAYS -> now.plus(DataRequestRules.LAST_REMINDER);
                case OVERDUE -> now;
            };
            // claimed by one update: another instance running the job finds them reminded already
            List<String> claimed = system(() -> cs.sql("UPDATE account_request SET " + column + " = now() WHERE status IN ('OPEN', 'IN_PROGRESS') "
                            + "AND due_at <= :horizon AND " + column + " IS NULL RETURNING type || ' ' || id || ', due ' || to_char(due_at, 'YYYY-MM-DD')")
                    .param("horizon", horizon).list(r -> r.getString(0)));
            if (claimed == null || claimed.isEmpty()) continue;
            mailer.sendNotice(inbox, null, (reminder == DataRequestRules.Reminder.OVERDUE ? "Overdue" : "Due soon") + ": privacy requests",
                    "These requests about account data need an answer:\n\n" + String.join("\n", claimed)
                            + "\n\nAnswer them in the platform console, under Privacy requests.", null);
        }
    }

    // ---- data exports

    /** The file first, then the row: a run that stops between the two deletes the (missing) file again next time. */
    private void exports(OffsetDateTime now) {
        var expired = system(() -> cs.sql("SELECT id, storage_key FROM account_export WHERE status = 'READY' AND expires_at <= :now LIMIT 1000")
                .param("now", now).rows());
        for (var e : expired == null ? List.<com.pointregister.factory.Row>of() : expired) {
            try {
                uploads.delete(e.getString("storage_key"));
                system(() -> cs.sql("""
                                UPDATE account_export SET status = 'EXPIRED', storage_key = NULL, updated_at = now(), version = version + 1
                                WHERE id = :id AND status = 'READY'""")
                        .param("id", e.get("id")).update());
            } catch (RuntimeException ex) {
                log.warn("Privacy: an expired data export could not be deleted: {}", ex.getClass().getSimpleName());
            }
        }
    }

    // ---- coming changes to the terms

    private void legalNotices(LocalDate today) {
        List<Doc> coming = LegalRules.coming(documents.published(), today).stream()
                .filter(d -> LegalRules.ANNOUNCED.contains(d.type())).toList();
        if (coming.isEmpty()) return;
        List<UUID> orgs = system(() -> cs.sql("SELECT legal_notice_orgs()").list(r -> (UUID) r.get(0)));
        for (UUID org : orgs == null ? List.<UUID>of() : orgs) {
            try {
                inOrganisation(org, () -> {
                    List<UUID> owners = cs.sql("""
                                    SELECT id FROM membership WHERE organisation_id = :org AND role_code = 'OWNER' AND status = 'ACTIVE' AND NOT service""")
                            .param("org", org).list(r -> (UUID) r.get(0));
                    if (owners.isEmpty()) return null;
                    for (Doc d : coming) {
                        String title = "The " + d.type().title() + " change on " + d.effectiveAt();
                        String body = "A new version of the " + d.type().title() + " takes effect on " + d.effectiveAt()
                                + (d.summary() == null || d.summary().isBlank() ? "." : ". What changes: " + d.summary())
                                + (d.requiresAcceptance()
                                ? " As an owner you accept it for the organisation; until then, from that date, the app asks you to."
                                : " Nothing to do: using Point Register after that date accepts it.");
                        notices.publish(NotificationService.Event.of("LEGAL_DOCUMENT_CHANGING", org, owners, title, body)
                                .about("legal_document", null, "/legal/" + d.type().slug() + "?version=" + d.version())
                                .once("LEGAL_DOCUMENT_CHANGING:" + d.type() + ":" + d.version()));
                    }
                    return null;
                });
            } catch (RuntimeException e) {
                log.warn("Privacy: legal notice failed for an organisation: {}", e.getClass().getSimpleName());
            }
        }
    }

    // ---- helpers

    private void step(String name, Runnable work) {
        try {
            work.run();
        } catch (RuntimeException e) {
            log.warn("Privacy job: {} failed: {}", name, e.getClass().getSimpleName());
        }
    }

    private <T> T system(Supplier<T> work) {
        return SystemContext.run(() -> tx.execute(s -> work.get()));
    }

    private <T> T inOrganisation(UUID org, Supplier<T> work) {
        return SystemContext.run(() -> tx.execute(s -> {
            TenantSession.bind(cs.getEm(), org, null);
            return work.get();
        }));
    }
}
