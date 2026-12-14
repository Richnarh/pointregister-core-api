package com.pointregister.privacy.application;

import com.pointregister.exception.ApiError;
import com.pointregister.platform.PlatformAudit;
import com.pointregister.platform.PlatformAuthService.PlatformAdmin;
import com.pointregister.platform.PlatformDb;
import com.pointregister.privacy.application.LegalRules.DocType;
import com.pointregister.utils.AppTime;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The platform console's side of the legal documents (on the platform connection): drafting a version, changing a
 * draft, publishing it, and throwing a draft away. A version is named after its effective date. A material change
 * ({@code requiresAcceptance}) takes effect at least 30 days after it is published, and signed-in people must accept it
 * from that date; owners are told when it is announced. A published version never changes (the database refuses).
 * Every step is in the platform audit log ({@code LEGAL_DOC_DRAFTED}, {@code LEGAL_DOC_PUBLISHED}, ...). Only the terms
 * are drafted and published now; the withdrawn types (privacy, cookies, dpa) stay listed as history (404 to change).
 */
@Service
public class PlatformLegalService {
    /** Notice of a material change (Legal to confirm). */
    public static final int NOTICE_DAYS = 30;

    private final PlatformDb db;
    private final PlatformAudit audit;
    private final LegalDocuments documents;

    PlatformLegalService(PlatformDb db, PlatformAudit audit, LegalDocuments documents) {
        this.db = db;
        this.audit = audit;
        this.documents = documents;
    }

    public record LegalRow(String type, String version, LocalDate effectiveAt, boolean requiresAcceptance, String summary,
                           OffsetDateTime publishedAt, String publishedBy, OffsetDateTime createdAt, String createdBy, long lockVersion,
                           String bodyMd) {
    }

    public record NewDraft(LocalDate effectiveAt, Boolean requiresAcceptance, String summary, String bodyMd) {
    }

    /** Only what is sent changes; {@code lockVersion} is the one read. */
    public record DraftPatch(Boolean requiresAcceptance, String summary, String bodyMd, Long lockVersion) {
    }

    public record PublishRequest(Long lockVersion) {
    }

    /** Every version of every type (drafts too), newest first, without the text. */
    public List<LegalRow> list() {
        return db.inTransaction(jdbc -> jdbc.query("""
                SELECT type, version, effective_at, requires_acceptance, summary, published_at, published_by, created_at, created_by,
                       lock_version, NULL AS body_md
                FROM legal_document ORDER BY type, effective_at DESC, created_at DESC""", (rs, n) -> row(rs)));
    }

    /** One version with its text: 404 {@code LEGAL_DOCUMENT_NOT_FOUND}. */
    public LegalRow get(String type, String version) {
        DocType t = DocType.parse(type);
        return db.inTransaction(jdbc -> find(jdbc, t, version));
    }

    /**
     * A new draft, named after its effective date. 400 {@code EFFECTIVE_AT_INVALID} (missing or past),
     * {@code NOTICE_TOO_SHORT} (a material change less than 30 days ahead), {@code SUMMARY_INVALID}, {@code BODY_INVALID};
     * 409 {@code LEGAL_VERSION_EXISTS}.
     */
    public LegalRow createDraft(PlatformAdmin admin, String type, NewDraft in, HttpServletRequest http) {
        DocType t = DocType.parseInUse(type);
        NewDraft body = in == null ? new NewDraft(null, null, null, null) : in;
        boolean requires = Boolean.TRUE.equals(body.requiresAcceptance());
        LocalDate effective = effectiveAt(body.effectiveAt(), requires);
        String summary = summary(body.summary());
        String text = body(body.bodyMd());
        String version = effective.toString();
        return db.inTransaction(jdbc -> {
            try {
                jdbc.update("""
                                INSERT INTO legal_document (type, version, effective_at, requires_acceptance, summary, body_md, created_by)
                                VALUES (?, ?, ?, ?, ?, ?, ?)""",
                        t.name(), version, effective, requires, summary, text, "platform:" + admin.email());
            } catch (DuplicateKeyException e) {
                throw new ApiError(HttpStatus.CONFLICT, "There is already a " + t.title() + " version for " + version + ".", "LEGAL_VERSION_EXISTS");
            }
            audit.write(jdbc, admin.id(), "LEGAL_DOC_DRAFTED", null, details(t, version, requires, effective), http);
            return find(jdbc, t, version);
        });
    }

    /**
     * Changes a draft. 404 {@code LEGAL_DOCUMENT_NOT_FOUND}; 400 {@code VERSION_REQUIRED}, {@code NOTICE_TOO_SHORT},
     * {@code SUMMARY_INVALID}, {@code BODY_INVALID}; 409 {@code LEGAL_DOC_PUBLISHED}, {@code VERSION_CONFLICT}.
     */
    public LegalRow updateDraft(PlatformAdmin admin, String type, String version, DraftPatch in, HttpServletRequest http) {
        DocType t = DocType.parseInUse(type);
        return db.inTransaction(jdbc -> {
            LegalRow before = find(jdbc, t, version);
            DraftPatch body = in == null ? new DraftPatch(null, null, null, null) : in;
            requireDraft(before, body.lockVersion());
            boolean requires = body.requiresAcceptance() == null ? before.requiresAcceptance() : body.requiresAcceptance();
            effectiveAt(before.effectiveAt(), requires);
            String summary = body.summary() == null ? before.summary() : summary(body.summary());
            String text = body.bodyMd() == null ? before.bodyMd() : body(body.bodyMd());
            int n = jdbc.update("""
                            UPDATE legal_document SET requires_acceptance = ?, summary = ?, body_md = ?, lock_version = lock_version + 1,
                                   updated_at = now(), updated_by = ?
                            WHERE type = ? AND version = ? AND lock_version = ? AND published_at IS NULL""",
                    requires, summary, text, "platform:" + admin.email(), t.name(), version, before.lockVersion());
            if (n == 0) throw conflict();
            audit.write(jdbc, admin.id(), "LEGAL_DOC_DRAFT_SAVED", null, details(t, version, requires, before.effectiveAt()), http);
            return find(jdbc, t, version);
        });
    }

    /**
     * Publishes a draft: from its effective date it is the version in force, and with {@code requiresAcceptance} everyone
     * must accept it. The dates are checked again. 404; 400 {@code VERSION_REQUIRED}, {@code EFFECTIVE_AT_INVALID},
     * {@code NOTICE_TOO_SHORT}; 409 {@code LEGAL_DOC_PUBLISHED}, {@code VERSION_CONFLICT}.
     */
    public LegalRow publish(PlatformAdmin admin, String type, String version, PublishRequest in, HttpServletRequest http) {
        DocType t = DocType.parseInUse(type);
        LegalRow published = db.inTransaction(jdbc -> {
            LegalRow before = find(jdbc, t, version);
            requireDraft(before, in == null ? null : in.lockVersion());
            effectiveAt(before.effectiveAt(), before.requiresAcceptance());
            int n = jdbc.update("""
                            UPDATE legal_document SET published_at = now(), published_by = ?, lock_version = lock_version + 1,
                                   updated_at = now(), updated_by = ?
                            WHERE type = ? AND version = ? AND lock_version = ? AND published_at IS NULL""",
                    "platform:" + admin.email(), "platform:" + admin.email(), t.name(), version, before.lockVersion());
            if (n == 0) throw conflict();
            audit.write(jdbc, admin.id(), "LEGAL_DOC_PUBLISHED", null, details(t, version, before.requiresAcceptance(), before.effectiveAt()), http);
            return find(jdbc, t, version);
        });
        documents.refresh();
        return published;
    }

    /** Throws a draft away. 404; 400 {@code VERSION_REQUIRED}; 409 {@code LEGAL_DOC_PUBLISHED}, {@code VERSION_CONFLICT}. */
    public void deleteDraft(PlatformAdmin admin, String type, String version, Long lockVersion, HttpServletRequest http) {
        DocType t = DocType.parse(type);
        db.inTransaction(jdbc -> {
            LegalRow before = find(jdbc, t, version);
            requireDraft(before, lockVersion);
            int n = jdbc.update("DELETE FROM legal_document WHERE type = ? AND version = ? AND lock_version = ? AND published_at IS NULL",
                    t.name(), version, before.lockVersion());
            if (n == 0) throw conflict();
            audit.write(jdbc, admin.id(), "LEGAL_DOC_DRAFT_DELETED", null, details(t, version, before.requiresAcceptance(), before.effectiveAt()), http);
            return null;
        });
    }

    // ---- checks

    /** Today or later; a material change at least {@link #NOTICE_DAYS} days ahead. */
    static LocalDate effectiveAt(LocalDate effectiveAt, boolean requiresAcceptance) {
        LocalDate today = AppTime.today();
        if (effectiveAt == null || effectiveAt.isBefore(today)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose an effective date, today or later.", "EFFECTIVE_AT_INVALID");
        }
        if (requiresAcceptance && effectiveAt.isBefore(today.plusDays(NOTICE_DAYS))) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A change that must be accepted takes effect at least " + NOTICE_DAYS
                    + " days after it is published.", "NOTICE_TOO_SHORT");
        }
        return effectiveAt;
    }

    static String summary(String summary) {
        String s = summary == null ? "" : summary.strip();
        if (s.length() > 2000) throw new ApiError(HttpStatus.BAD_REQUEST, "The summary of changes is at most 2,000 characters.", "SUMMARY_INVALID");
        return s;
    }

    static String body(String body) {
        if (body == null || body.isBlank() || body.length() > 200_000) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Write the document (at most 200,000 characters).", "BODY_INVALID");
        }
        return body;
    }

    private static void requireDraft(LegalRow row, Long lockVersion) {
        if (lockVersion == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (row.publishedAt() != null) {
            throw new ApiError(HttpStatus.CONFLICT, "This version is published and cannot change. Draft a new version.", "LEGAL_DOC_PUBLISHED");
        }
        if (lockVersion != row.lockVersion()) throw conflict();
    }

    private static ApiError conflict() {
        return new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
    }

    private static Map<String, Object> details(DocType t, String version, boolean requires, LocalDate effective) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("type", t.name());
        d.put("version", version);
        d.put("effectiveAt", effective.toString());
        d.put("requiresAcceptance", requires);
        return d;
    }

    private static LegalRow find(JdbcTemplate jdbc, DocType t, String version) {
        if (version == null || version.length() > 20) throw notFound();
        List<LegalRow> rows = jdbc.query("""
                SELECT type, version, effective_at, requires_acceptance, summary, published_at, published_by, created_at, created_by,
                       lock_version, body_md
                FROM legal_document WHERE type = ? AND version = ?""", (rs, n) -> row(rs), t.name(), version);
        if (rows.isEmpty()) throw notFound();
        return rows.getFirst();
    }

    private static ApiError notFound() {
        return new ApiError(HttpStatus.NOT_FOUND, "Document not found", "LEGAL_DOCUMENT_NOT_FOUND");
    }

    private static LegalRow row(ResultSet rs) throws SQLException {
        return new LegalRow(DocType.valueOf(rs.getString("type")).slug(), rs.getString("version"), rs.getObject("effective_at", LocalDate.class),
                rs.getBoolean("requires_acceptance"), rs.getString("summary"), time(rs.getTimestamp("published_at")),
                rs.getString("published_by"), time(rs.getTimestamp("created_at")), rs.getString("created_by"), rs.getLong("lock_version"),
                rs.getString("body_md"));
    }

    private static OffsetDateTime time(Timestamp t) {
        return t == null ? null : t.toInstant().atOffset(ZoneOffset.UTC);
    }
}
