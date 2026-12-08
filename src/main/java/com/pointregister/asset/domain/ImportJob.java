package com.pointregister.asset.domain;

import com.pointregister.entities.OrganisationRecord;
import com.pointregister.factory.QueryBuilder;
import jakarta.persistence.*;

import java.time.OffsetDateTime;
import java.util.UUID;

/** One Excel import: the checked upload, its report (in import_row_error) and, once committed, how many assets it added. */
@Entity
@Table(name = "import_job")
public class ImportJob extends OrganisationRecord {
    /** VALIDATED: every row fits and it can be committed; INVALID: see the errors; IMPORTED: done. */
    public enum Status { VALIDATED, INVALID, IMPORTED }

    /** CREATE: each row registers a new asset; UPDATE: each row changes an existing one, found by its code. */
    public enum Mode { CREATE, UPDATE }

    public static final String _mode = "mode";
    @Enumerated(EnumType.STRING)
    @Column(name = "mode", nullable = false)
    private Mode mode = Mode.CREATE;

    public static final String _sectorCode = "sectorCode";
    @Column(name = "sector_code", nullable = false)
    private String sectorCode;

    @Column(name = "file_key", nullable = false)
    private String fileKey;

    @Column(name = "file_name")
    private String fileName;

    public static final String _status = "status";
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false)
    private Status status;

    @Column(name = "row_count", nullable = false)
    private int rowCount;

    @Column(name = "error_count", nullable = false)
    private int errorCount;

    @Column(name = "imported_count", nullable = false)
    private int importedCount;

    @Column(name = "uploaded_by")
    private UUID uploadedBy;

    @Column(name = "validated_at")
    private OffsetDateTime validatedAt;

    @Column(name = "imported_at")
    private OffsetDateTime importedAt;

    public String getSectorCode() {
        return sectorCode;
    }

    public void setSectorCode(String sectorCode) {
        this.sectorCode = sectorCode;
    }

    public String getFileKey() {
        return fileKey;
    }

    public void setFileKey(String fileKey) {
        this.fileKey = fileKey;
    }

    public String getFileName() {
        return fileName;
    }

    public void setFileName(String fileName) {
        this.fileName = fileName;
    }

    public Mode getMode() {
        return mode;
    }

    public void setMode(Mode mode) {
        this.mode = mode;
    }

    public Status getStatus() {
        return status;
    }

    public void setStatus(Status status) {
        this.status = status;
    }

    public int getRowCount() {
        return rowCount;
    }

    public void setRowCount(int rowCount) {
        this.rowCount = rowCount;
    }

    public int getErrorCount() {
        return errorCount;
    }

    public void setErrorCount(int errorCount) {
        this.errorCount = errorCount;
    }

    public int getImportedCount() {
        return importedCount;
    }

    public void setImportedCount(int importedCount) {
        this.importedCount = importedCount;
    }

    public UUID getUploadedBy() {
        return uploadedBy;
    }

    public void setUploadedBy(UUID uploadedBy) {
        this.uploadedBy = uploadedBy;
    }

    public OffsetDateTime getValidatedAt() {
        return validatedAt;
    }

    public void setValidatedAt(OffsetDateTime validatedAt) {
        this.validatedAt = validatedAt;
    }

    public OffsetDateTime getImportedAt() {
        return importedAt;
    }

    public void setImportedAt(OffsetDateTime importedAt) {
        this.importedAt = importedAt;
    }

    public static QueryBuilder<ImportJob> query(EntityManager em) {
        return new QueryBuilder<>(em, ImportJob.class);
    }
}
