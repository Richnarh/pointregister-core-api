package com.pointregister.organisation.application;

import com.pointregister.audit.application.AuditService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.organisation.api.OrganisationDTO;
import com.pointregister.organisation.domain.Organisation;
import com.pointregister.reference.application.ReferenceService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/** The active organisation's details, and creating a new organisation at sign-up. */
@Service
@Transactional(readOnly = true, noRollbackFor = com.pointregister.exception.ApiError.class)
public class OrganisationService {
    private static final int CODE_ATTEMPTS = 5;

    private final CrudService cs;
    private final AuditService audit;
    private final ReferenceService reference;
    private final com.pointregister.notification.Mailer mailer;
    private final com.pointregister.storage.Uploads uploads;

    public OrganisationService(CrudService cs, AuditService audit, ReferenceService reference,
                               com.pointregister.notification.Mailer mailer, com.pointregister.storage.Uploads uploads) {
        this.cs = cs;
        this.audit = audit;
        this.reference = reference;
        this.mailer = mailer;
        this.uploads = uploads;
    }

    /**
     * Sets who must use two-factor authentication. Needs a sign-in within the last 10 minutes. The person setting it
     * must already have 2FA when the new policy covers them, so they cannot lock themselves out. Members newly
     * covered who have no 2FA are told by email; their sessions end at the next request and their next sign-in only
     * lets them set it up.
     */
    @Transactional
    public OrganisationDTO updateSecurityPolicy(Organisation.MfaPolicy policy, long version) {
        com.pointregister.utils.RequestContext ctx = com.pointregister.utils.RequestContext.requireRecentAuth();
        Organisation organisation = cs.getById(Organisation.class, ctx.organisationId());
        if (version != organisation.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "The organisation was changed by someone else. Reload and try again.", "VERSION_CONFLICT");
        }
        Organisation.MfaPolicy previous = organisation.getMfaPolicy();
        if (previous == policy) return toDto(organisation);
        com.pointregister.identity.domain.AppUser actor = cs.getById(com.pointregister.identity.domain.AppUser.class, ctx.userId());
        // the policy would end this very session otherwise
        if (policy.covers(ctx.role()) && (!actor.isMfaEnabled() || !ctx.amr().contains("mfa"))) {
            throw new ApiError(HttpStatus.CONFLICT, actor.isMfaEnabled()
                    ? "Sign in again with your two-factor code first." : "Turn on two-factor authentication for yourself first.",
                    "MFA_REQUIRED_FIRST");
        }
        organisation.setMfaPolicy(policy);
        cs.save(organisation);
        cs.flush();
        audit.record(organisation.getId(), ctx.userId(), "SECURITY_POLICY_CHANGED", "organisation", organisation.getId(),
                Map.of("mfaPolicy", List.of(previous.name(), policy.name())));

        // native: members' emails live in app_user; only active members without 2FA whom the new policy covers
        List<Object[]> affected = cs.getEm().createNativeQuery("""
                        SELECT (CASE WHEN u.notification_email_verified_at IS NOT NULL THEN u.notification_email ELSE u.email END)::text,
                               u.full_name, m.role_code
                        FROM membership m JOIN app_user u ON u.id = m.user_id
                        WHERE m.organisation_id = :org AND m.status = 'ACTIVE' AND NOT u.mfa_enabled AND NOT m.service""")
                .setParameter("org", organisation.getId())
                .getResultList();
        for (Object[] row : affected) {
            if (policy.covers((String) row[2]) && !previous.covers((String) row[2])) {
                mailer.sendSecurityNotice((String) row[0], (String) row[1], organisation.getName()
                        + " now requires two-factor authentication. The next time you sign in you will be asked to set up "
                        + "an authenticator app.");
            }
        }
        return toDto(organisation);
    }

    public OrganisationDTO current() {
        return toDto(cs.getById(Organisation.class, CurrentUser.organisationId()));
    }

    @Transactional
    public OrganisationDTO update(OrganisationDTO dto) {
        Organisation organisation = cs.getById(Organisation.class, CurrentUser.organisationId());
        if (dto.getVersion() != null && dto.getVersion() != organisation.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "The organisation was changed by someone else. Reload and try again.", "VERSION_CONFLICT");
        }
        if (dto.getName() != null && dto.getName().isBlank()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Enter the organisation name.", "NAME_REQUIRED");
        }
        if (dto.getRegionCode() != null && !reference.regionExists(dto.getRegionCode())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose a valid region.", "REGION_INVALID");
        }
        Map<String, Object> changes = changes(organisation, dto);
        JavaUtils.copyNonNull(dto, organisation, OrganisationDTO.READ_ONLY);
        organisation.setName(organisation.getName().trim());
        organisation.setRegionCode(organisation.getRegionCode().trim().toUpperCase(Locale.ROOT));
        cs.save(organisation);
        cs.flush();
        return toDto(organisation);
    }

    /**
     * Inserts a new organisation with a fresh code (ORG- plus 6 Crockford Base32 characters), retrying on the rare
     * collision. The caller has already bound {@code id} as the transaction's organisation.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = com.pointregister.exception.ApiError.class)
    public Organisation createForSignup(UUID id, String name, String regionCode) {
        for (int attempt = 0; attempt < CODE_ATTEMPTS; attempt++) {
            String code = "ORG-" + JavaUtils.crockford(6);
            // ON CONFLICT: codes of other organisations are invisible under row-level security, but the unique index
            // still arbitrates, so a taken code inserts nothing and we draw another
            int inserted = cs.sql("""
                            INSERT INTO organisation (id, code, name, region_code, created_at, updated_at)
                            VALUES (:id, :code, :name, :region, :now, :now)
                            ON CONFLICT (code) DO NOTHING""")
                    .param("id", id)
                    .param("code", code)
                    .param("name", name)
                    .param("region", regionCode)
                    .param("now", AppTime.now())
                    .update();
            if (inserted == 1) return cs.getById(Organisation.class, id);
        }
        throw new IllegalStateException("Could not draw a free organisation code");
    }

    /** The organisations the signed-in person belongs to, by name (for the switcher). */
    public List<Organisation> byIds(Collection<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        return Organisation.query(cs.getEm()).whereIn(Organisation._id, ids).orderByAsc(Organisation._name).list();
    }

    private static Map<String, Object> changes(Organisation o, OrganisationDTO dto) {
        Map<String, Object> changes = new LinkedHashMap<>();
        diff(changes, "name", o.getName(), dto.getName());
        diff(changes, "regionCode", o.getRegionCode(), dto.getRegionCode());
        diff(changes, "city", o.getCity(), dto.getCity());
        diff(changes, "digitalAddress", o.getDigitalAddress(), dto.getDigitalAddress());
        diff(changes, "registrationNumber", o.getRegistrationNumber(), dto.getRegistrationNumber());
        diff(changes, "tin", o.getTin(), dto.getTin());
        return changes;
    }

    private static void diff(Map<String, Object> changes, String field, String before, String after) {
        if (after != null && !after.equals(before)) changes.put(field, Arrays.asList(before, after));
    }

    public OrganisationDTO toDto(Organisation organisation) {
        OrganisationDTO dto = JavaUtils.copyNonNull(organisation, new OrganisationDTO());
        dto.setLogoUrl(uploads.downloadUrl(organisation.getLogoKey()));
        return dto;
    }
}
