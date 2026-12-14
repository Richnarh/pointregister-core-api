package com.pointregister.privacy.application;

import com.pointregister.exception.ApiError;
import com.pointregister.notification.Mailer;
import com.pointregister.platform.PlatformAudit;
import com.pointregister.platform.PlatformAuthService.PlatformAdmin;
import com.pointregister.platform.PlatformDb;
import com.pointregister.utils.JavaUtils;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The platform console's privacy work (on the platform connection): answering people's requests about their account
 * data, seeing organisations' overdue data requests (that one is late, never what it says), and recording security
 * incidents (s.31) with every notice sent: to the Data Protection Commission, to the owners of each affected
 * organisation (in the app and by email), and to affected people. Everything is in the platform audit log.
 */
@Service
public class PlatformPrivacyService {
    private final PlatformDb db;
    private final PlatformAudit audit;
    private final IncidentNotifier notifier;
    private final Mailer mailer;

    PlatformPrivacyService(PlatformDb db, PlatformAudit audit, IncidentNotifier notifier, Mailer mailer) {
        this.db = db;
        this.audit = audit;
        this.notifier = notifier;
        this.mailer = mailer;
    }

    // ---- account requests

    public record AccountRequestRow(UUID id, String requesterEmail, String requesterName, String type, String details, String status,
                                    OffsetDateTime dueAt, boolean overdue, String handledBy, OffsetDateTime closedAt, String outcome,
                                    OffsetDateTime createdAt, long version) {
    }

    public record AccountRequestPatch(String status, String outcome, Long version) {
    }

    /** {@code status}: open (default), closed or all; open ones by due date. */
    public List<AccountRequestRow> accountRequests(String status) {
        String s = status == null ? "open" : status.trim().toLowerCase(Locale.ROOT);
        String where = switch (s) {
            case "closed" -> "WHERE status IN ('DONE', 'REFUSED')";
            case "all" -> "";
            default -> "WHERE status IN ('OPEN', 'IN_PROGRESS')";
        };
        String order = s.equals("open") ? " ORDER BY due_at" : " ORDER BY created_at DESC";
        return db.inTransaction(jdbc -> jdbc.query("SELECT * FROM account_request " + where + order + " LIMIT 500",
                (rs, n) -> accountRow(rs)));
    }

    /**
     * Moves a request on, or closes it with an outcome. 404 {@code NOT_FOUND}; 400 {@code VERSION_REQUIRED},
     * {@code STATUS_INVALID}, {@code OUTCOME_REQUIRED}, {@code OUTCOME_INVALID}; 409 {@code VERSION_CONFLICT},
     * {@code DATA_REQUEST_CLOSED}.
     */
    public AccountRequestRow updateAccountRequest(PlatformAdmin admin, UUID id, AccountRequestPatch in, HttpServletRequest http) {
        return db.inTransaction(jdbc -> {
            AccountRequestRow before = accountRequest(jdbc, id);
            AccountRequestPatch body = in == null ? new AccountRequestPatch(null, null, null) : in;
            if (body.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
            if (body.version() != before.version()) throw conflict();
            String outcome = body.outcome() == null ? before.outcome() : DataRequestRules.outcome(body.outcome());
            String to = DataRequestRules.transition(before.status(), body.status(), outcome);
            if (DataRequestRules.closed(before.status())) throw new ApiError(HttpStatus.CONFLICT, "This request is closed.", "DATA_REQUEST_CLOSED");
            boolean closing = DataRequestRules.closed(to);
            int n = jdbc.update("""
                            UPDATE account_request SET status = ?, outcome = ?, handled_by = ?,
                                   closed_at = CASE WHEN ? THEN now() ELSE closed_at END,
                                   version = version + 1, updated_at = now(), updated_by = ?
                            WHERE id = ? AND version = ?""",
                    to, outcome, "platform:" + admin.email(), closing, "platform:" + admin.email(), id, before.version());
            if (n == 0) throw conflict();
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("accountRequestId", id.toString());
            d.put("type", before.type());
            d.put("from", before.status());
            d.put("to", to);
            audit.write(jdbc, admin.id(), "ACCOUNT_REQUEST_UPDATED", null, d, http);
            AccountRequestRow after = accountRequest(jdbc, id);
            if (closing) {
                mailer.sendNotice(after.requesterEmail(), after.requesterName(), "Your privacy request: " + (to.equals("DONE") ? "done" : "answered"),
                        "We have answered your " + after.type().toLowerCase(Locale.ROOT) + " request.\n\n" + outcome, "/account/privacy");
            }
            return after;
        });
    }

    public record OverdueRequest(UUID id, UUID organisationId, String organisationName, String type, String status,
                                 OffsetDateTime receivedAt, OffsetDateTime dueAt) {
    }

    /** Organisations' data requests past their due date: which and how late, never what they say or who asked. */
    public List<OverdueRequest> overdueDataRequests() {
        return db.inTransaction(jdbc -> jdbc.query("SELECT * FROM data_requests_overdue()", (rs, n) -> new OverdueRequest(
                rs.getObject("id", UUID.class), rs.getObject("organisation_id", UUID.class), rs.getString("organisation_name"),
                rs.getString("type"), rs.getString("status"), time(rs.getTimestamp("received_at")), time(rs.getTimestamp("due_at")))));
    }

    // ---- security incidents

    public record IncidentRow(UUID id, String title, OffsetDateTime foundAt, OffsetDateTime confirmedAt, String description,
                              String dataAffected, List<UUID> affectedOrgs, Integer peopleAffected, String status, String actions,
                              OffsetDateTime dpcNotifiedAt, OffsetDateTime closedAt, OffsetDateTime createdAt, String createdBy,
                              long lockVersion, List<NoticeRow> notices) {
    }

    public record NoticeRow(UUID id, String audience, UUID organisationId, String recipient, String subject, OffsetDateTime sentAt,
                            String sentBy) {
    }

    public record NewIncident(String title, OffsetDateTime foundAt, String description, String dataAffected, List<UUID> affectedOrgs,
                              Integer peopleAffected) {
    }

    /** Only what is sent changes. {@code confirmedAt}: when it was confirmed as a breach (the 48-hour clock starts). */
    public record IncidentPatch(String title, String description, String dataAffected, List<UUID> affectedOrgs, Integer peopleAffected,
                                String status, String actions, OffsetDateTime confirmedAt, Long lockVersion) {
    }

    /**
     * {@code audience}: DPC (the Commission; {@code recipient} optional, an email it is sent to), CUSTOMER (the owners of
     * each of {@code organisationIds}, which must be affected organisations) or INDIVIDUAL ({@code recipient}: their email).
     */
    public record NoticeRequest(String audience, List<UUID> organisationIds, String recipient, String subject, String body) {
    }

    public record NoticeTemplate(String audience, String subject, String body) {
    }

    public List<IncidentRow> incidents() {
        return db.inTransaction(jdbc -> jdbc.query("SELECT * FROM security_incident ORDER BY found_at DESC LIMIT 200",
                (rs, n) -> incidentRow(rs, List.of())));
    }

    /** 404 {@code NOT_FOUND}. */
    public IncidentRow incident(UUID id) {
        return db.inTransaction(jdbc -> incident(jdbc, id));
    }

    /** 400 {@code TITLE_INVALID}, {@code FOUND_AT_INVALID}, {@code DESCRIPTION_INVALID}, {@code ORGANISATION_NOT_FOUND}, ... */
    public IncidentRow createIncident(PlatformAdmin admin, NewIncident in, HttpServletRequest http) {
        NewIncident body = in == null ? new NewIncident(null, null, null, null, null, null) : in;
        String title = IncidentRules.title(body.title());
        OffsetDateTime found = IncidentRules.foundAt(body.foundAt());
        String description = IncidentRules.description(body.description());
        String data = IncidentRules.text(body.dataAffected(), 4000, "DATA_AFFECTED_INVALID");
        Integer people = IncidentRules.people(body.peopleAffected());
        List<UUID> orgs = body.affectedOrgs() == null ? List.of() : body.affectedOrgs().stream().distinct().toList();
        UUID id = JavaUtils.genId();
        return db.inTransaction(jdbc -> {
            requireOrganisations(jdbc, orgs);
            jdbc.update("""
                            INSERT INTO security_incident (id, title, found_at, description, data_affected, affected_orgs, people_affected, created_by)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                    id, title, Timestamp.from(found.toInstant()), description, data, uuidArray(jdbc, orgs), people, "platform:" + admin.email());
            audit.write(jdbc, admin.id(), "INCIDENT_RECORDED", null, Map.of("incidentId", id.toString(), "title", title), http);
            return incident(jdbc, id);
        });
    }

    /**
     * 404 {@code NOT_FOUND}; 400 {@code VERSION_REQUIRED}, {@code STATUS_INVALID} and the field checks; 409
     * {@code VERSION_CONFLICT}, {@code INCIDENT_CLOSED}.
     */
    public IncidentRow updateIncident(PlatformAdmin admin, UUID id, IncidentPatch in, HttpServletRequest http) {
        return db.inTransaction(jdbc -> {
            IncidentRow before = incident(jdbc, id);
            IncidentPatch body = in == null ? new IncidentPatch(null, null, null, null, null, null, null, null, null) : in;
            if (body.lockVersion() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
            if (body.lockVersion() != before.lockVersion()) throw conflict();
            if ("CLOSED".equals(before.status())) throw new ApiError(HttpStatus.CONFLICT, "This incident is closed.", "INCIDENT_CLOSED");
            String title = body.title() == null ? before.title() : IncidentRules.title(body.title());
            String description = body.description() == null ? before.description() : IncidentRules.description(body.description());
            String data = body.dataAffected() == null ? before.dataAffected() : IncidentRules.text(body.dataAffected(), 4000, "DATA_AFFECTED_INVALID");
            String actions = body.actions() == null ? before.actions() : IncidentRules.text(body.actions(), 20000, "ACTIONS_INVALID");
            Integer people = body.peopleAffected() == null ? before.peopleAffected() : IncidentRules.people(body.peopleAffected());
            List<UUID> orgs = body.affectedOrgs() == null ? before.affectedOrgs() : body.affectedOrgs().stream().distinct().toList();
            String status = IncidentRules.status(body.status(), before.status());
            OffsetDateTime confirmed = body.confirmedAt() == null ? before.confirmedAt() : IncidentRules.confirmedAt(body.confirmedAt(), before.foundAt());
            requireOrganisations(jdbc, orgs);
            int n = jdbc.update("""
                            UPDATE security_incident SET title = ?, description = ?, data_affected = ?, actions = ?, people_affected = ?,
                                   affected_orgs = ?, status = ?, confirmed_at = ?, closed_at = CASE WHEN ? = 'CLOSED' THEN now() ELSE NULL END,
                                   lock_version = lock_version + 1, updated_at = now(), updated_by = ?
                            WHERE id = ? AND lock_version = ?""",
                    title, description, data, actions, people, uuidArray(jdbc, orgs), status,
                    confirmed == null ? null : Timestamp.from(confirmed.toInstant()), status, "platform:" + admin.email(), id, before.lockVersion());
            if (n == 0) throw conflict();
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("incidentId", id.toString());
            if (!status.equals(before.status())) d.put("status", Map.of("from", before.status(), "to", status));
            audit.write(jdbc, admin.id(), "INCIDENT_UPDATED", null, d, http);
            return incident(jdbc, id);
        });
    }

    /**
     * Sends a notice and records it on the incident. 404 {@code NOT_FOUND}; 400 {@code AUDIENCE_INVALID},
     * {@code SUBJECT_INVALID}, {@code BODY_INVALID}, {@code RECIPIENT_INVALID}, {@code ORGANISATIONS_REQUIRED},
     * {@code ORGANISATION_NOT_AFFECTED}.
     */
    public IncidentRow sendNotice(PlatformAdmin admin, UUID id, NoticeRequest in, HttpServletRequest http) {
        IncidentRow incident = incident(id);
        if ("CLOSED".equals(incident.status())) throw new ApiError(HttpStatus.CONFLICT, "This incident is closed.", "INCIDENT_CLOSED");
        NoticeRequest body = in == null ? new NoticeRequest(null, null, null, null, null) : in;
        String audience = IncidentRules.audience(body.audience());
        String subject = IncidentRules.subject(body.subject());
        String text = IncidentRules.body(body.body());
        String recipient = IncidentRules.recipient(audience, body.recipient());
        List<UUID> orgs = List.of();
        if (audience.equals("CUSTOMER")) {
            orgs = body.organisationIds() == null ? List.of() : body.organisationIds().stream().distinct().toList();
            if (orgs.isEmpty()) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the affected organisations to tell.", "ORGANISATIONS_REQUIRED");
            }
            if (!incident.affectedOrgs().containsAll(orgs)) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Add the organisation to the incident's affected organisations first.",
                        "ORGANISATION_NOT_AFFECTED");
            }
        }
        String by = "platform:" + admin.email();
        List<UUID> targets = orgs;
        // each organisation's notice is logged as soon as it is sent: a later failure never leaves a send unrecorded
        for (UUID org : targets) {
            UUID noticeId = JavaUtils.genId();
            int owners = notifier.notifyOwners(org, noticeId, subject, text);
            db.inTransaction(jdbc -> {
                insertNotice(jdbc, noticeId, id, audience, org, owners + " owner(s)", subject, text, by);
                return null;
            });
        }
        db.inTransaction(jdbc -> {
            if (!audience.equals("CUSTOMER")) {
                if (recipient != null) mailer.sendNotice(recipient, null, subject, text, null);
                insertNotice(jdbc, JavaUtils.genId(), id, audience, null, recipient, subject, text, by);
                if (audience.equals("DPC")) {
                    jdbc.update("UPDATE security_incident SET dpc_notified_at = coalesce(dpc_notified_at, now()) WHERE id = ?", id);
                }
            }
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("incidentId", id.toString());
            d.put("audience", audience);
            if (!targets.isEmpty()) d.put("organisations", targets.stream().map(UUID::toString).toList());
            audit.write(jdbc, admin.id(), "INCIDENT_NOTICE_SENT", null, d, http);
            return null;
        });
        return incident(id);
    }

    /** Starting wording for each audience; staff fill in the brackets. */
    public List<NoticeTemplate> templates() {
        return IncidentRules.TEMPLATES;
    }

    // ---- helpers

    private void insertNotice(JdbcTemplate jdbc, UUID noticeId, UUID incidentId, String audience, UUID org, String recipient, String subject,
                              String body, String by) {
        jdbc.update("""
                        INSERT INTO security_incident_notice (id, incident_id, audience, organisation_id, recipient, subject, body, sent_by)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                noticeId, incidentId, audience, org, recipient, subject, body, by);
    }

    private static void requireOrganisations(JdbcTemplate jdbc, List<UUID> orgs) {
        if (orgs.isEmpty()) return;
        if (orgs.size() > 500) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 500 organisations.", "ORGANISATION_NOT_FOUND");
        Integer found = jdbc.queryForObject("SELECT count(*) FROM organisation WHERE id = ANY (?)", Integer.class, uuidArray(jdbc, orgs));
        if (found == null || found != orgs.size()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "One of the organisations does not exist.", "ORGANISATION_NOT_FOUND");
        }
    }

    private static Array uuidArray(JdbcTemplate jdbc, List<UUID> ids) {
        return jdbc.execute((java.sql.Connection c) -> c.createArrayOf("uuid", ids.toArray()));
    }

    private IncidentRow incident(JdbcTemplate jdbc, UUID id) {
        List<NoticeRow> notices = jdbc.query("""
                SELECT id, audience, organisation_id, recipient, subject, sent_at, sent_by FROM security_incident_notice
                WHERE incident_id = ? ORDER BY sent_at""", (rs, n) -> new NoticeRow(rs.getObject("id", UUID.class), rs.getString("audience"),
                rs.getObject("organisation_id", UUID.class), rs.getString("recipient"), rs.getString("subject"),
                time(rs.getTimestamp("sent_at")), rs.getString("sent_by")), id);
        List<IncidentRow> rows = jdbc.query("SELECT * FROM security_incident WHERE id = ?", (rs, n) -> incidentRow(rs, notices), id);
        if (rows.isEmpty()) throw new ApiError(HttpStatus.NOT_FOUND, "Incident not found", "NOT_FOUND");
        return rows.getFirst();
    }

    private static IncidentRow incidentRow(ResultSet rs, List<NoticeRow> notices) throws SQLException {
        Array a = rs.getArray("affected_orgs");
        List<UUID> orgs = new ArrayList<>();
        if (a != null) for (Object o : (Object[]) a.getArray()) orgs.add((UUID) o);
        Object people = rs.getObject("people_affected");
        return new IncidentRow(rs.getObject("id", UUID.class), rs.getString("title"), time(rs.getTimestamp("found_at")),
                time(rs.getTimestamp("confirmed_at")), rs.getString("description"), rs.getString("data_affected"), orgs,
                people == null ? null : ((Number) people).intValue(), rs.getString("status"), rs.getString("actions"),
                time(rs.getTimestamp("dpc_notified_at")), time(rs.getTimestamp("closed_at")), time(rs.getTimestamp("created_at")),
                rs.getString("created_by"), rs.getLong("lock_version"), notices);
    }

    private AccountRequestRow accountRequest(JdbcTemplate jdbc, UUID id) {
        List<AccountRequestRow> rows = jdbc.query("SELECT * FROM account_request WHERE id = ?", (rs, n) -> accountRow(rs), id);
        if (rows.isEmpty()) throw new ApiError(HttpStatus.NOT_FOUND, "Request not found", "NOT_FOUND");
        return rows.getFirst();
    }

    private static AccountRequestRow accountRow(ResultSet rs) throws SQLException {
        String status = rs.getString("status");
        OffsetDateTime due = time(rs.getTimestamp("due_at"));
        boolean open = status.equals("OPEN") || status.equals("IN_PROGRESS");
        return new AccountRequestRow(rs.getObject("id", UUID.class), rs.getString("requester_email"), rs.getString("requester_name"),
                rs.getString("type"), rs.getString("details"), status, due, open && due != null && due.isBefore(com.pointregister.utils.AppTime.now()),
                rs.getString("handled_by"), time(rs.getTimestamp("closed_at")), rs.getString("outcome"), time(rs.getTimestamp("created_at")),
                rs.getLong("version"));
    }

    private static ApiError conflict() {
        return new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
    }

    private static OffsetDateTime time(Timestamp t) {
        return t == null ? null : t.toInstant().atOffset(ZoneOffset.UTC);
    }
}
