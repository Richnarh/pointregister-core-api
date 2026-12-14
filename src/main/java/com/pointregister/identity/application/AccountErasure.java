package com.pointregister.identity.application;

import com.pointregister.access.application.MemberService;
import com.pointregister.audit.application.AuditService;
import com.pointregister.config.SystemContext;
import com.pointregister.config.TenantSession;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.identity.domain.AppUser;
import com.pointregister.privacy.application.AccountExports;
import com.pointregister.privacy.application.PrivacySettings;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.RequestContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Erasing one's own account ({@code DELETE /me}, a sign-in within the last 10 minutes). The person can no longer sign
 * in or be contacted: their email, name, phone, password, linked Google or Apple accounts, second factors, sessions,
 * privacy settings and data exports go. The row stays, de-identified, because organisations' records point at it: in
 * each organisation they belonged to, their name now reads "Former member" with a short internal id, and their email
 * in the records' created-by and updated-by becomes {@code former-member:<id>}. Their membership there is removed.
 * <p>
 * Kept, for the reasons the Privacy Policy gives: each organisation's audit log (it is the organisation's record), the
 * acceptances of the legal documents (6 years), requests about their data (3 years after closing), and billing records.
 * An owner hands ownership over first (409 {@code OWNER_MUST_HAND_OVER}): an organisation always has an owner.
 */
@Service
public class AccountErasure {
    private final CrudService cs;
    private final AuditService audit;
    private final MemberService members;
    private final PrivacySettings privacy;
    private final AccountExports exports;
    private final TransactionTemplate tx;

    public AccountErasure(CrudService cs, AuditService audit, MemberService members, PrivacySettings privacy, AccountExports exports,
                          PlatformTransactionManager tm) {
        this.cs = cs;
        this.audit = audit;
        this.members = members;
        this.privacy = privacy;
        this.exports = exports;
        this.tx = new TransactionTemplate(tm);
        this.tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** The name an erased person shows as. */
    public static String formerName(UUID userId) {
        return "Former member " + shortId(userId);
    }

    /** What their email becomes in records' created-by and updated-by. */
    public static String alias(UUID userId) {
        return "former-member:" + shortId(userId);
    }

    static String shortId(UUID userId) {
        return userId.toString().replace("-", "").substring(24).toUpperCase(Locale.ROOT);
    }

    private record Joined(UUID organisationId, UUID membershipId, String role, String status) {
    }

    /** 401 {@code REAUTH_REQUIRED}; 409 {@code OWNER_MUST_HAND_OVER}. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void eraseMine() {
        RequestContext ctx = RequestContext.requireRecentAuth();
        if (ctx.isSupport() || ctx.isApiKey()) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Only the person can erase their account.", "NOT_ALLOWED");
        }
        UUID userId = ctx.userId();
        // every organisation the person belongs to, whatever the one signed in to: the system context, each bound in turn
        SystemContext.run(() -> tx.execute(s -> {
            erase(userId);
            return null;
        }));
    }

    /** The work of {@link #eraseMine}, in the caller's system-context transaction. */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    void erase(UUID userId) {
        AppUser user = cs.getById(AppUser.class, userId);
        if (user.getErasedAt() != null) return;
        TenantSession.bind(cs.getEm(), null, userId);
        List<Joined> joined = cs.sql("SELECT organisation_id, id, role_code, status FROM membership WHERE user_id = :user")
                .param("user", userId)
                .list(r -> new Joined((UUID) r.get("organisation_id"), (UUID) r.get("id"), r.getString("role_code"), r.getString("status")));
        if (joined.stream().anyMatch(j -> "OWNER".equals(j.role()) && "ACTIVE".equals(j.status()))) {
            throw new ApiError(HttpStatus.CONFLICT, "You own an organisation. Hand ownership to another member first, "
                    + "or ask us to close the organisation.", "OWNER_MUST_HAND_OVER");
        }
        String email = user.getEmail();
        String alias = alias(userId);
        for (Joined j : joined) {
            TenantSession.bind(cs.getEm(), j.organisationId(), userId);
            // written while the person is still identifiable, so the organisation knows who left
            audit.record(j.organisationId(), userId, "ACCOUNT_ERASED", "app_user", userId, null);
            // removed first: saving the membership stamps updated_by with the email, which deidentify_actor then replaces
            members.removeForErasedAccount(j.organisationId(), userId);
            // no more contact: the SMS consent (their phone), mail and texts still waiting to go, their invitations' address
            cs.sql("DELETE FROM sms_consent WHERE organisation_id = :org AND membership_id = :m")
                    .param("org", j.organisationId()).param("m", j.membershipId()).update();
            cs.sql("""
                            UPDATE delivery SET status = 'FAILED', to_address = 'erased', error = 'Account erased', next_attempt_at = NULL
                            WHERE organisation_id = :org AND status IN ('QUEUED', 'HELD_QUIET')
                              AND notification_id IN (SELECT id FROM notification WHERE organisation_id = :org AND recipient_membership_id = :m)""")
                    .param("org", j.organisationId()).param("m", j.membershipId()).update();
            cs.sql("UPDATE invitation SET email = :erased WHERE organisation_id = :org AND lower(email) = lower(:email)")
                    .param("erased", "erased-" + userId + "@erased.invalid").param("org", j.organisationId()).param("email", email).update();
            cs.flush();
            cs.sql("SELECT deidentify_actor(:email, :alias)").param("email", email).param("alias", alias).scalar(Integer.class);
        }
        TenantSession.bind(cs.getEm(), null, userId);
        privacy.erase(userId);
        exports.eraseFor(userId);

        for (String table : List.of("user_identity", "mfa_challenge", "mfa_code", "recovery_code", "mfa_factor", "email_token", "phone_otp")) {
            cs.sql("DELETE FROM " + table + " WHERE user_id = :user").param("user", userId).update();
        }
        cs.sql("DELETE FROM refresh_token WHERE user_id = :user").param("user", userId).update();

        OffsetDateTime now = AppTime.now();
        user.setEmail("erased-" + userId + "@erased.invalid");
        user.setFullName(formerName(userId));
        user.setPhoneE164(null);
        user.setPhoneVerifiedAt(null);
        user.setPasswordHash(null);
        user.setStatus(AppUser.Status.DISABLED);
        user.setMfaEnabled(false);
        user.setFailedLogins(0);
        user.setLockedUntil(null);
        user.setNotificationEmail(null);
        user.setNotificationEmailVerifiedAt(null);
        user.setSetupProgress("{}");
        user.setSessionsRevokedAt(now);
        user.setErasedAt(now);
        cs.save(user);
        cs.flush();
        // the saves above stamped the email as the changer (the person is still the signed-in one): their own rows get the alias
        cs.sql("UPDATE app_user SET created_by = CASE WHEN created_by = :email THEN :alias ELSE created_by END, updated_by = :alias WHERE id = :user")
                .param("email", email).param("alias", alias).param("user", userId).update();
        cs.sql("""
                        UPDATE account_export SET created_by = CASE WHEN created_by = :email THEN :alias ELSE created_by END,
                               updated_by = CASE WHEN updated_by = :email THEN :alias ELSE updated_by END
                        WHERE user_id = :user""")
                .param("email", email).param("alias", alias).param("user", userId).update();
    }
}
