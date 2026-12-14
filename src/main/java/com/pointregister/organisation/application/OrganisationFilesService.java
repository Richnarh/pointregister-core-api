package com.pointregister.organisation.application;

import com.pointregister.audit.application.AuditService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.organisation.domain.Organisation;
import com.pointregister.organisation.domain.VerificationDocument;
import com.pointregister.storage.Uploads;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.*;

/**
 * The organisation's logo (PNG or JPG, at most 2 MB, under {@code org/<id>/branding/}) and its verification
 * documents (PDF, PNG or JPG, at most 10 MB each, under {@code org/<id>/verification/}). Both are uploaded straight to
 * storage with a pre-signed ticket, then confirmed here.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = com.pointregister.exception.ApiError.class)
public class OrganisationFilesService {
    static final long LOGO_MAX = 2L * 1024 * 1024;
    static final long DOCUMENT_MAX = 10L * 1024 * 1024;
    static final int MAX_DOCUMENTS = 10;
    static final String BRANDING = "branding";
    static final String VERIFICATION = "verification";
    /**
     * The business documents an organisation may send for verification. No personal ID (a decision of 2026-12-14): an
     * owner's Ghana Card or passport is not asked for. Documents sent earlier as OWNER_ID are still listed and reviewed.
     */
    public static final Set<String> DOCUMENT_KINDS = Set.of("REGISTRATION_CERTIFICATE", "TIN_CERTIFICATE",
            "OPERATING_LICENCE", "OTHER");

    private final CrudService cs;
    private final Uploads uploads;
    private final AuditService audit;

    public OrganisationFilesService(CrudService cs, Uploads uploads, AuditService audit) {
        this.cs = cs;
        this.uploads = uploads;
        this.audit = audit;
    }

    // ---- logo

    public Uploads.Ticket logoTicket(String contentType, long size) {
        return uploads.ticket(CurrentUser.organisationId(), BRANDING, contentType, size, LOGO_MAX, Uploads.IMAGE_TYPES);
    }

    /** The logo's bytes (for printing it, on labels), or null when there is none or it can't be read. */
    @Transactional(readOnly = true)
    public byte[] logoBytes() {
        Organisation organisation = cs.getById(Organisation.class, CurrentUser.organisationId());
        if (organisation.getLogoKey() == null) return null;
        try {
            return uploads.read(organisation.getId(), BRANDING, organisation.getLogoKey());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Uses an uploaded logo; the previous one is deleted. */
    @Transactional
    public Organisation setLogo(String key) {
        Organisation organisation = cs.getById(Organisation.class, CurrentUser.organisationId());
        String stored = uploads.confirm(organisation.getId(), BRANDING, key, LOGO_MAX, Uploads.IMAGE_TYPES.keySet());
        String previous = organisation.getLogoKey();
        organisation.setLogoKey(stored);
        cs.save(organisation);
        cs.flush();
        if (previous != null && !previous.equals(stored)) deleteAfterCommit(previous);
        return organisation;
    }

    @Transactional
    public Organisation removeLogo() {
        Organisation organisation = cs.getById(Organisation.class, CurrentUser.organisationId());
        String previous = organisation.getLogoKey();
        organisation.setLogoKey(null);
        cs.save(organisation);
        cs.flush();
        deleteAfterCommit(previous);
        return organisation;
    }

    /** The platform reviews verification: it never submits it for the organisation (separation of duties). */
    private static void refuseSupport() {
        if (com.pointregister.utils.RequestContext.current().isSupport()) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Verification is submitted by the organisation itself.", "NOT_IN_SUPPORT_SESSION");
        }
    }

    /** The file goes once the change that stopped using it has committed (a rollback keeps both). */
    private void deleteAfterCommit(String key) {
        if (key == null) return;
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        try {
                            uploads.delete(key);
                        } catch (RuntimeException ignored) {
                            // an orphaned file is harmless
                        }
                    }
                });
    }

    public String logoUrl(Organisation organisation) {
        return uploads.downloadUrl(organisation.getLogoKey());
    }

    // ---- verification

    public Uploads.Ticket documentTicket(String contentType, long size) {
        refuseSupport();
        return uploads.ticket(CurrentUser.organisationId(), VERIFICATION, contentType, size, DOCUMENT_MAX, Uploads.DOCUMENT_TYPES);
    }

    public record DocumentRequest(String key, String type) {
    }

    public record DocumentView(UUID id, String type, OffsetDateTime submittedAt, String decision, String note, String url) {
    }

    public record VerificationView(String status, List<DocumentView> documents) {
    }

    /**
     * Submits uploaded documents for review: the organisation's verification status becomes {@code PENDING} (also after
     * a rejection). Refused while it is already verified.
     */
    @Transactional
    public VerificationView submit(List<DocumentRequest> documents) {
        refuseSupport();
        if (documents == null || documents.isEmpty()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Add at least one document.", "DOCUMENTS_REQUIRED");
        }
        if (documents.size() > MAX_DOCUMENTS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Send at most " + MAX_DOCUMENTS + " documents at a time.", "TOO_MANY_DOCUMENTS");
        }
        Organisation organisation = cs.getById(Organisation.class, CurrentUser.organisationId());
        if (organisation.getVerificationStatus() == Organisation.VerificationStatus.VERIFIED) {
            throw new ApiError(HttpStatus.CONFLICT, "The organisation is already verified.", "ALREADY_VERIFIED");
        }
        Set<String> seen = new HashSet<>();
        OffsetDateTime now = AppTime.now();
        for (DocumentRequest d : documents) {
            String kind = d.type() == null ? "" : d.type().trim().toUpperCase(Locale.ROOT);
            if (!DOCUMENT_KINDS.contains(kind)) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Choose a valid document type.", "DOCUMENT_TYPE_INVALID");
            }
            if (!seen.add(d.key())) continue;
            String stored = uploads.confirm(organisation.getId(), VERIFICATION, d.key(), DOCUMENT_MAX, Uploads.DOCUMENT_TYPES.keySet());
            VerificationDocument document = new VerificationDocument();
            document.setOrganisationId(organisation.getId());
            document.setStorageKey(stored);
            document.setType(kind);
            document.setSubmittedAt(now);
            cs.save(document);
        }
        Organisation.VerificationStatus previous = organisation.getVerificationStatus();
        organisation.setVerificationStatus(Organisation.VerificationStatus.PENDING);
        cs.save(organisation);
        cs.flush();
        audit.record(organisation.getId(), CurrentUser.id(), "VERIFICATION_SUBMITTED", "organisation", organisation.getId(),
                Map.of("verificationStatus", List.of(previous.name(), "PENDING"), "documents", seen.size()));
        return verification();
    }

    public VerificationView verification() {
        Organisation organisation = cs.getById(Organisation.class, CurrentUser.organisationId());
        List<DocumentView> documents = VerificationDocument.query(cs.getEm())
                .where(VerificationDocument._organisationId, organisation.getId())
                .orderByDesc(VerificationDocument._submittedAt)
                .list().stream()
                .map(d -> new DocumentView(d.getId(), d.getType(), d.getSubmittedAt(),
                        d.getDecision() == null ? null : d.getDecision().name(), d.getNote(), uploads.downloadUrl(d.getStorageKey())))
                .toList();
        return new VerificationView(organisation.getVerificationStatus().name(), documents);
    }
}
