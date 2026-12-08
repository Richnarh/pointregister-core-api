package com.pointregister.access.application;

import com.pointregister.access.domain.Membership;
import com.pointregister.factory.CrudService;
import com.pointregister.organisation.domain.Organisation;
import com.pointregister.utils.RequestContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Checks on every authenticated request that the token's membership is still active, still has the token's role,
 * and that its organisation is not suspended. Runs after the JWT filter has set the context, so row-level security
 * already applies.
 */
@Service
public class MembershipGuard {
    public static final String ACCESS_REVOKED = "ACCESS_REVOKED";
    public static final String ORGANISATION_SUSPENDED = "ORGANISATION_SUSPENDED";
    public static final String PERMISSIONS_CHANGED = "PERMISSIONS_CHANGED";
    /** The organisation now requires two-factor authentication of this person, who has none yet. */
    public static final String MFA_ENROLMENT_REQUIRED = "MFA_ENROLMENT_REQUIRED";
    /** The organisation requires two-factor authentication and this session did not pass it: sign in again. */
    public static final String MFA_REQUIRED = "MFA_REQUIRED";
    /** Every session of the person was ended (a password reset): sign in again. */
    public static final String SESSION_ENDED = "SESSION_ENDED";
    /** The support grant behind a support session expired or was revoked. */
    public static final String SUPPORT_ENDED = "SUPPORT_ENDED";

    /** A support session lasts while its grant is active (not revoked, not expired) and the organisation is active. */
    private String supportDenial(RequestContext ctx) {
        Organisation organisation = cs.findById(Organisation.class, ctx.organisationId()).orElse(null);
        if (organisation == null || organisation.getStatus() == Organisation.Status.SUSPENDED) return SUPPORT_ENDED;
        String adminStatus = cs.sql("SELECT status FROM platform_admin WHERE id = :admin")
                .param("admin", ctx.support().adminId()).scalar(String.class);
        if (!"ACTIVE".equals(adminStatus)) return SUPPORT_ENDED;
        Long live = cs.sql("""
                        SELECT count(*) FROM support_grant WHERE id = :grant AND organisation_id = :org AND revoked_at IS NULL
                          AND starts_at <= now() AND expires_at > now() AND (platform_admin_id IS NULL OR platform_admin_id = :admin)
                          AND (access = 'WRITE' OR NOT :write)""")
                .param("grant", ctx.support().grantId())
                .param("org", ctx.organisationId())
                .param("admin", ctx.support().adminId())
                .param("write", ctx.support().write())
                .scalar(Long.class);
        return live == null || live == 0 ? SUPPORT_ENDED : null;
    }

    /**
     * An API key's service membership must still be active and a service membership, with the role the key was read
     * with, and the organisation not suspended. Two-factor policy and sign-in sessions do not apply to keys.
     */
    private String keyDenial(RequestContext ctx) {
        Membership membership = cs.findById(Membership.class, ctx.membershipId()).orElse(null);
        if (membership == null || !membership.isActive() || !membership.isService()
                || !membership.getUserId().equals(ctx.userId()) || !membership.getRoleCode().equals(ctx.role())) {
            return ACCESS_REVOKED;
        }
        Organisation organisation = cs.findById(Organisation.class, ctx.organisationId()).orElse(null);
        if (organisation == null) return ACCESS_REVOKED;
        if (organisation.getStatus() == Organisation.Status.SUSPENDED) return ORGANISATION_SUSPENDED;
        return null;
    }

    private final CrudService cs;

    public MembershipGuard(CrudService cs) {
        this.cs = cs;
    }

    /** Null when the request may go on, else the denial code. */
    @Transactional(readOnly = true, noRollbackFor = com.pointregister.exception.ApiError.class)
    public String denialFor(RequestContext ctx) {
        if (ctx.isSupport()) return supportDenial(ctx);
        if (ctx.isApiKey()) return keyDenial(ctx);
        Membership membership = cs.findById(Membership.class, ctx.membershipId()).orElse(null);
        if (membership == null || !membership.isActive() || !membership.getUserId().equals(ctx.userId())) {
            return ACCESS_REVOKED;
        }
        Organisation organisation = cs.findById(Organisation.class, ctx.organisationId()).orElse(null);
        if (organisation == null) return ACCESS_REVOKED;
        if (organisation.getStatus() == Organisation.Status.SUSPENDED) return ORGANISATION_SUSPENDED;
        if (!membership.getRoleCode().equals(ctx.role())) return PERMISSIONS_CHANGED;
        com.pointregister.identity.domain.AppUser person = cs.findById(com.pointregister.identity.domain.AppUser.class, ctx.userId()).orElse(null);
        if (person == null || person.getStatus() == com.pointregister.identity.domain.AppUser.Status.DISABLED) return ACCESS_REVOKED;
        // every session ended (a password reset): tokens issued before it stop now, not at their expiry
        if (person.getSessionsRevokedAt() != null && (ctx.issuedAt() == null
                || ctx.issuedAt().isBefore(person.getSessionsRevokedAt().toInstant()))) {
            return SESSION_ENDED;
        }
        // a covered session that did not pass 2FA (policy turned on, a new role, or a session from before enrolment)
        // ends at its next request
        if (!ctx.enrolOnly() && organisation.getMfaPolicy().covers(membership.getRoleCode()) && !ctx.amr().contains("mfa")) {
            return person.isMfaEnabled() ? MFA_REQUIRED : MFA_ENROLMENT_REQUIRED;
        }
        return null;
    }
}
