package com.pointregister.report.application;

import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Row;
import com.pointregister.media.application.MediaService;
import com.pointregister.report.domain.DataExport;
import com.pointregister.storage.Uploads;
import com.pointregister.utils.AppTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Builds a full data export in the background, as the person who asked (their security context, so every
 * transaction is bound to their organisation under row-level security): the organisation's tables as CSV, a page at
 * a time, its files when asked, into a ZIP on a temporary file, then into private storage. One export at a time on
 * this server; at most {@value #MAX_BYTES} bytes.
 */
@Component
class ExportWorker {
    private static final Logger log = LoggerFactory.getLogger(ExportWorker.class);
    /** The ZIP is stored in one piece (the storage client takes bytes), so it is kept to this size. */
    static final long MAX_BYTES = 200L * 1024 * 1024;
    private static final int PAGE = 5000;
    static final String AREA = "exports";

    /**
     * The organisation's tables in the export, in a sensible reading order. Secrets (sessions, codes, tokens,
     * invitations) are not organisation data and are left out. The audit log ({@link #AUDIT_TABLE}) and the members
     * ({@code members.csv}: name, email, role, sectors) come only for a requester who may see them.
     */
    static final List<String> TABLES = List.of("branch", "location", "organisation_sector", "asset_category", "field_definition",
            "category_field", "asset_code_setting", "code_pattern", "asset", "asset_event", "asset_code_alias", "evidence_rule",
            "custody_assignment", "damage_report", "asset_exit", "approval_rule", "approval", "third_party", "movement_route_setting",
            "movement", "movement_item", "movement_step", "stocktake", "stocktake_scope", "stocktake_scan", "stocktake_variance", "stocktake_extra",
            "inventory_snapshot_run", "inventory_snapshot", "media");
    static final String AUDIT_TABLE = "audit_log";

    private final CrudService cs;
    private final MediaService media;
    private final Uploads uploads;
    private final TransactionTemplate tx;
    private final TransactionTemplate read;
    private final ExecutorService executor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "data-export");
        t.setDaemon(true);
        return t;
    });

    ExportWorker(CrudService cs, MediaService media, Uploads uploads, PlatformTransactionManager transactions) {
        this.cs = cs;
        this.media = media;
        this.uploads = uploads;
        this.tx = new TransactionTemplate(transactions);
        this.read = new TransactionTemplate(transactions);
        this.read.setReadOnly(true);
    }

    void start(UUID exportId, SecurityContext context) {
        executor.submit(() -> {
            SecurityContextHolder.setContext(context);
            try {
                run(exportId);
            } finally {
                SecurityContextHolder.clearContext();
            }
        });
    }

    void run(UUID exportId) {
        Path file = null;
        try {
            // only a job still QUEUED starts (one taken as lost, and replaced, never wakes up), and only while the requester
            // is still an active member reaching the whole organisation
            DataExport e = tx.execute(s -> {
                int started = cs.sql("UPDATE data_export SET status = 'RUNNING', started_at = now(), version = version + 1"
                                + " WHERE id = :id AND status = 'QUEUED'")
                        .param("id", exportId)
                        .update();
                if (started == 0) return null;
                cs.getEm().clear();
                return cs.getById(DataExport.class, exportId);
            });
            if (e == null) return;
            if (!requesterStillAllowed(e)) {
                throw new ApiError(org.springframework.http.HttpStatus.FORBIDDEN, "The person who asked can no longer export the "
                        + "whole organisation.", "WHOLE_ORGANISATION_ONLY");
            }
            UUID org = e.getOrganisationId();
            file = Files.createTempFile("export-", ".zip");
            int tables = 0, files = 0;
            try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(file)))) {
                for (String table : TABLES) {
                    zip.putNextEntry(new ZipEntry("data/" + table + ".csv"));
                    writeTable(zip, table, org);
                    zip.closeEntry();
                    tables++;
                    checkSize(file);
                }
                if (e.isIncludeAudit()) {
                    zip.putNextEntry(new ZipEntry("data/" + AUDIT_TABLE + ".csv"));
                    writeTable(zip, AUDIT_TABLE, org);
                    zip.closeEntry();
                    tables++;
                }
                if (e.isIncludeMembers()) {
                    zip.putNextEntry(new ZipEntry("data/members.csv"));
                    writeMembers(zip, org);
                    zip.closeEntry();
                    tables++;
                }
                if (e.isIncludeMedia()) files = writeFiles(zip, file);
                zip.putNextEntry(new ZipEntry("README.txt"));
                zip.write(readme(e, tables, files).getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            checkSize(file);
            byte[] bytes = Files.readAllBytes(file);
            String key = uploads.store(org, AREA, exportId + ".zip", bytes, "application/zip");
            int t = tables, f = files;
            tx.executeWithoutResult(s -> {
                DataExport x = cs.getById(DataExport.class, exportId);
                x.setStatus(DataExport.Status.DONE);
                x.setFinishedAt(AppTime.now());
                x.setStorageKey(key);
                x.setSizeBytes((long) bytes.length);
                x.setTables(t);
                x.setFiles(f);
                cs.save(x);
            });
        } catch (RuntimeException | IOException ex) {
            log.warn("Data export {} failed: {}", exportId, ex.getClass().getSimpleName());
            String why = ex instanceof ApiError a ? a.getMessage() : "The export could not be made. Try again, or ask without the files.";
            try {
                tx.executeWithoutResult(s -> {
                    DataExport x = cs.getById(DataExport.class, exportId);
                    x.setStatus(DataExport.Status.FAILED);
                    x.setFinishedAt(AppTime.now());
                    x.setError(why.length() > 500 ? why.substring(0, 500) : why);
                    cs.save(x);
                });
            } catch (RuntimeException ignored) {
                // the export stays RUNNING and shows as failed once stale
            }
        } finally {
            if (file != null) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException ignored) {
                    // a temporary file the system cleans up
                }
            }
        }
    }

    /** One table of the organisation, a page at a time by id. */
    private void writeTable(OutputStream out, String table, UUID org) throws IOException {
        if (!TABLES.contains(table) && !AUDIT_TABLE.equals(table)) throw new IllegalArgumentException("Not an exported table: " + table);
        ExportCsv.bom(out);
        UUID after = new UUID(0, 0);
        boolean header = false;
        while (true) {
            UUID from = after;
            List<Row> rows = read.execute(s -> cs.sql("SELECT * FROM " + table + " WHERE organisation_id = :org AND id > :after ORDER BY id")
                    .param("org", org)
                    .param("after", from)
                    .setMaxResults(PAGE)
                    .list(r -> r));
            if (rows == null || rows.isEmpty()) return;
            if (!header) {
                ExportCsv.row(out, rows.getFirst().labels());
                header = true;
            }
            for (Row r : rows) {
                List<Object> cells = new ArrayList<>(r.size());
                for (int i = 0; i < r.size(); i++) cells.add(value(r.get(i)));
                ExportCsv.row(out, cells);
            }
            after = (UUID) rows.getLast().get("id");
            if (rows.size() < PAGE) return;
        }
    }

    private void writeMembers(OutputStream out, UUID org) throws IOException {
        ExportCsv.bom(out);
        ExportCsv.row(out, List.of("membership_id", "full_name", "email", "role_code", "status", "branch_scope", "home_branch_id", "joined_at"));
        List<Row> rows = read.execute(s -> cs.sql("""
                        SELECT m.id, u.full_name, u.email::text AS email, m.role_code, m.status, m.branch_scope, m.home_branch_id, m.joined_at
                        FROM membership m JOIN app_user u ON u.id = m.user_id WHERE m.organisation_id = :org AND NOT m.service ORDER BY m.id""")
                .param("org", org)
                .list(r -> r));
        for (Row r : rows == null ? List.<Row>of() : rows) {
            List<Object> cells = new ArrayList<>();
            for (int i = 0; i < r.size(); i++) cells.add(value(r.get(i)));
            ExportCsv.row(out, cells);
        }
    }

    /** The organisation's attached files, a batch at a time: {@code files/<record type>/<record id>/<file id>-<name>}. */
    private int writeFiles(ZipOutputStream zip, Path file) throws IOException {
        int count = 0;
        UUID after = null;
        while (true) {
            UUID from = after;
            List<MediaService.MediaView> batch = read.execute(s -> media.exportBatch(from, 50));
            if (batch == null || batch.isEmpty()) return count;
            for (MediaService.MediaView m : batch) {
                // one file in memory at a time
                byte[] content = read.execute(s -> media.exportContent(m.id()));
                if (content != null) {
                    zip.putNextEntry(new ZipEntry("files/" + m.targetType() + "/" + m.targetId() + "/" + m.id() + "-"
                            + safeName(m.fileName())));
                    zip.write(content);
                    zip.closeEntry();
                    count++;
                }
                checkSize(file);
            }
            after = batch.getLast().id();
        }
    }

    /** The requester is still an active member whose role may report and who reaches every branch and sector. */
    private boolean requesterStillAllowed(DataExport e) {
        if (e.getRequestedByMembershipId() == null) return false;
        Long ok = read.execute(s -> cs.sql("""
                        SELECT count(*) FROM membership m JOIN role_permission rp ON rp.role_code = m.role_code
                        WHERE m.id = :member AND m.organisation_id = :org AND m.status = 'ACTIVE' AND m.branch_scope = 'ALL'
                          AND m.sector_scope = 'ALL' AND rp.permission_code = 'REPORT_VIEW'""")
                .param("member", e.getRequestedByMembershipId())
                .param("org", e.getOrganisationId())
                .scalar(Long.class));
        return ok != null && ok > 0;
    }

    private static void checkSize(Path file) throws IOException {
        if (Files.size(file) > MAX_BYTES) {
            throw new ApiError(org.springframework.http.HttpStatus.BAD_REQUEST, "The export is larger than "
                    + (MAX_BYTES / 1024 / 1024) + " MB. Ask for it without the files.", "EXPORT_TOO_LARGE");
        }
    }

    private static Object value(Object v) {
        if (v instanceof OffsetDateTime t) return t.toString();
        if (v instanceof java.sql.Timestamp t) return t.toInstant().toString();
        return v == null ? null : v.toString();
    }

    /** A file name safe inside a ZIP: no folders, no control characters, at most 100 characters. */
    static String safeName(String name) {
        if (name == null || name.isBlank()) return "file";
        String s = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").strip();
        while (s.startsWith(".")) s = s.substring(1);
        if (s.isEmpty()) s = "file";
        return s.length() > 100 ? s.substring(s.length() - 100) : s;
    }

    private static String readme(DataExport e, int tables, int files) {
        return "Point Register data export, made " + AppTime.now() + ".\r\n"
                + "data/: one CSV file per table (UTF-8), " + tables + " in all; ids link the tables to each other.\r\n"
                + (e.isIncludeMedia() ? "files/: " + files + " files (photos and documents), by record type and record id.\r\n"
                : "Files (photos and documents) were not included.\r\n");
    }
}
