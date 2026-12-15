package com.pointregister.privacy.application;

import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.privacy.application.LegalRules.Doc;
import com.pointregister.privacy.application.LegalRules.DocType;
import com.pointregister.utils.AppTime;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * The published legal documents (global; only the platform console publishes them: {@link PlatformLegalService}).
 * The list of published versions, without their text, is kept in memory for a minute: the acceptance gate reads it
 * on every signed-in request, and a new version is announced weeks before it takes effect.
 */
@Service
@Transactional(readOnly = true)
public class LegalDocuments {
    static final Duration CACHE = Duration.ofMinutes(1);

    private final CrudService cs;
    private final TransactionTemplate readOnly;
    private volatile Snapshot snapshot;

    private record Snapshot(List<Doc> published, long loadedAt) {
    }

    public LegalDocuments(CrudService cs, PlatformTransactionManager tm) {
        this.cs = cs;
        this.readOnly = new TransactionTemplate(tm);
        this.readOnly.setReadOnly(true);
        this.readOnly.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** A version with its text, for the public pages. */
    public record DocumentView(String type, String title, String version, LocalDate effectiveAt, boolean requiresAcceptance,
                               String summary, OffsetDateTime publishedAt, String bodyMd) {
    }

    /** A version in the version picker (no text). */
    public record VersionRef(String version, LocalDate effectiveAt, boolean requiresAcceptance, String summary,
                             OffsetDateTime publishedAt, boolean current) {
    }

    /**
     * Whether any version in effect needs acceptance: the signed-in gate's first check, outside any transaction (a
     * connection only once a minute, to reload the list). Almost always false.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
    public boolean anyRequired() {
        return !LegalRules.requiredAll(published(), com.pointregister.utils.AppTime.today()).isEmpty();
    }

    /** Every published version of every type (no text), at most a minute old. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.SUPPORTS)
    public List<Doc> published() {
        Snapshot s = snapshot;
        long now = System.nanoTime();
        if (s == null || now - s.loadedAt() > CACHE.toNanos()) {
            List<Doc> docs = readOnly.execute(status -> cs.sql("""
                            SELECT type, version, effective_at, requires_acceptance, summary, published_at
                            FROM legal_document WHERE published_at IS NOT NULL""")
                    .list(r -> new Doc(DocType.valueOf(r.getString("type")), r.getString("version"), r.getLocalDate("effective_at"),
                            Boolean.TRUE.equals(r.get("requires_acceptance")), r.getString("summary"), r.getOffsetDateTime("published_at"))));
            s = new Snapshot(docs == null ? List.of() : List.copyOf(docs), now);
            snapshot = s;
        }
        return s.published();
    }

    /** Forget the cached list (after a publish on this instance, and in tests). */
    public void refresh() {
        snapshot = null;
    }

    /** {@code GET /legal/{type}}: the version in effect today. 404 {@code LEGAL_DOCUMENT_NOT_FOUND}. */
    public DocumentView current(String type) {
        DocType t = DocType.parseInUse(type);
        Doc doc = LegalRules.current(published(), t, AppTime.today())
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Document not found", "LEGAL_DOCUMENT_NOT_FOUND"));
        return load(t, doc.version());
    }

    /**
     * {@code GET /legal/{type}/versions}: the published versions, newest first, the current one flagged; once a final
     * version exists, without the drafts.
     */
    public List<VersionRef> versions(String type) {
        DocType t = DocType.parseInUse(type);
        List<Doc> docs = published();
        String current = LegalRules.current(docs, t, AppTime.today()).map(Doc::version).orElse(null);
        return LegalRules.listed(docs, t).stream()
                .map(d -> new VersionRef(d.version(), d.effectiveAt(), d.requiresAcceptance(), d.summary(), d.publishedAt(),
                        d.version().equals(current)))
                .toList();
    }

    /** {@code GET /legal/{type}/versions/{version}}: a published version (announced ones too). 404 otherwise. */
    public DocumentView version(String type, String version) {
        return load(DocType.parseInUse(type), version);
    }

    /** {@code GET /legal/{type}/versions/{version}/pdf}: the version as a PDF, from the same text. 404 otherwise. */
    public byte[] pdf(String type, String version) {
        DocumentView d = version(type, version);
        return LegalPdf.render(d.title(), d.version(), d.effectiveAt(), d.bodyMd());
    }

    private DocumentView load(DocType t, String version) {
        if (version == null || version.length() > 20) throw notFound();
        List<DocumentView> found = cs.sql("""
                        SELECT version, effective_at, requires_acceptance, summary, published_at, body_md FROM legal_document
                        WHERE type = :type AND version = :version AND published_at IS NOT NULL""")
                .param("type", t.name()).param("version", version)
                .list(r -> new DocumentView(t.slug(), t.title(), r.getString("version"), r.getLocalDate("effective_at"),
                        Boolean.TRUE.equals(r.get("requires_acceptance")), r.getString("summary"), r.getOffsetDateTime("published_at"),
                        r.getString("body_md")));
        if (found.isEmpty()) throw notFound();
        return found.getFirst();
    }

    private static ApiError notFound() {
        return new ApiError(HttpStatus.NOT_FOUND, "Document not found", "LEGAL_DOCUMENT_NOT_FOUND");
    }
}
