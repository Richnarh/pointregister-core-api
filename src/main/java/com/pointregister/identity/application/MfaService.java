package com.pointregister.identity.application;

import com.pointregister.audit.application.AuditService;
import com.pointregister.config.TenantSession;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.identity.api.MfaRecords.*;
import com.pointregister.identity.domain.AppUser;
import com.pointregister.identity.domain.MfaChallenge;
import com.pointregister.identity.domain.MfaCode;
import com.pointregister.identity.domain.MfaFactor;
import com.pointregister.identity.domain.RecoveryCode;
import com.pointregister.notification.TextMessages;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import com.pointregister.utils.RequestContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Two-factor authentication: an authenticator app (TOTP), SMS and email codes as backups, single-use recovery
 * codes, and the challenge a sign-in must answer once the person has a confirmed factor.
 * <p>
 * The authenticator comes first: SMS and email codes are backups, added only beside a confirmed authenticator and
 * removed with the last one. SMS needs a verified phone. Their codes follow {@link OneTimeCodes} (6 digits, 5 minutes,
 * 5 attempts, resend after 60 seconds, 3 every 15 minutes); a sign-in code is sent on request
 * ({@code POST /auth/mfa/send}) and works only for its own challenge.
 * <p>
 * Enrolling: {@link #startTotp} makes an unconfirmed factor and returns its secret; {@link #confirmTotp} checks a
 * first code, switches 2FA on and returns 10 recovery codes (once). Removing a factor or making new recovery codes
 * needs a recent sign-in and a current code.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = com.pointregister.exception.ApiError.class)
public class MfaService {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(MfaService.class);
    static final Duration CHALLENGE_TTL = Duration.ofMinutes(5);
    static final int MAX_CHALLENGE_ATTEMPTS = 5;
    static final int RECOVERY_CODES = 10;

    private final CrudService cs;
    private final SecretBox secrets;
    private final AuditService audit;
    private final TokenService tokens;
    private final com.pointregister.notification.Mailer mailer;
    private final TextMessages texts;
    private final String issuer;
    /** Set after construction: AuthService depends on this service too. */
    private FailureCounter failures;

    /** Counts a failed sign-in (AuthService), without a constructor cycle. */
    public interface FailureCounter {
        void countFailure(AppUser user, OffsetDateTime now, String method);
    }

    @org.springframework.beans.factory.annotation.Autowired
    void setFailureCounter(@org.springframework.context.annotation.Lazy FailureCounter failures) {
        this.failures = failures;
    }

    public MfaService(CrudService cs, SecretBox secrets, AuditService audit, TokenService tokens,
                      com.pointregister.notification.Mailer mailer, TextMessages texts,
                      @Value("${system.company-name:Point Register}") String issuer) {
        this.cs = cs;
        this.secrets = secrets;
        this.audit = audit;
        this.tokens = tokens;
        this.mailer = mailer;
        this.texts = texts;
        this.issuer = issuer;
    }

    // ---- managing one's own factors (signed in)

    public MfaStatus status() {
        UUID userId = CurrentUser.id();
        AppUser user = cs.getById(AppUser.class, userId);
        List<FactorView> factors = MfaFactor.query(cs.getEm())
                .where(MfaFactor._userId, userId)
                .orderByAsc(MfaFactor._createdAt)
                .list().stream()
                .map(f -> new FactorView(f.getId(), f.getType().name(), f.isConfirmed(), f.getCreatedAt(), f.getLastUsedAt(),
                        destination(user, f.getType())))
                .toList();
        return new MfaStatus(user.isMfaEnabled(), factors, (int) unusedRecoveryCodes(userId));
    }

    @Transactional
    public TotpSetup startTotp() {
        // with an authenticator already confirmed this stages its replacement (a new phone); confirming the new one
        // needs a code from the current one or a recovery code, and swaps them
        AppUser user = cs.getById(AppUser.class, RequestContext.requireRecentAuth().userId());
        // an earlier unfinished setup is replaced
        MfaFactor.query(cs.getEm())
                .where(MfaFactor._userId, user.getId())
                .andWhere(MfaFactor._type, MfaFactor.Type.TOTP)
                .andWhereIsNull(MfaFactor._confirmedAt)
                .delete();
        String secret = Totp.newSecret();
        MfaFactor factor = new MfaFactor();
        factor.setUserId(user.getId());
        factor.setType(MfaFactor.Type.TOTP);
        factor.setSecretEncrypted(secrets.encrypt(secret));
        cs.save(factor);
        cs.flush();
        return new TotpSetup(factor.getId(), secret, Totp.uri(issuer, user.getEmail(), secret));
    }

    /** Confirms the authenticator with a first code; switches 2FA on. Recovery codes come back the first time only. */
    @Transactional(noRollbackFor = ApiError.class)
    public TotpConfirmed confirmTotp(String code, String currentCode) {
        RequestContext ctx = RequestContext.requireRecentAuth();
        AppUser user = cs.getById(AppUser.class, ctx.userId());
        List<MfaFactor> current = MfaFactor.query(cs.getEm())
                .where(MfaFactor._userId, user.getId())
                .andWhere(MfaFactor._type, MfaFactor.Type.TOTP)
                .andWhereIsNotNull(MfaFactor._confirmedAt)
                .list();
        if (!current.isEmpty() && JavaUtils.trimToNull(currentCode) == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Enter a code from your current authenticator, or a recovery code.", "CURRENT_CODE_REQUIRED");
        }
        MfaFactor factor = MfaFactor.query(cs.getEm())
                .where(MfaFactor._userId, user.getId())
                .andWhere(MfaFactor._type, MfaFactor.Type.TOTP)
                .andWhereIsNull(MfaFactor._confirmedAt)
                .orderByDesc(MfaFactor._createdAt)
                .limit(1)
                .execute();
        if (factor == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Set up the authenticator app first.", "TOTP_NOT_STARTED");
        }
        String pending = readable(factor);
        if (pending == null) {
            // stored under another key (a local restart without a fixed key, or a key rotated): start the setup again
            throw new ApiError(HttpStatus.CONFLICT, "This authenticator setup can no longer be checked. Start the setup again.", "TOTP_RESTART");
        }
        OptionalLong step = Totp.verify(pending, code, AppTime.now().toInstant(), null);
        if (step.isEmpty()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "That code is not right. Check the time on your phone and try again.", "CODE_INVALID");
        }
        // the current code last: it is spent when used (a recovery code, an authenticator step), so only once the rest holds
        if (!current.isEmpty()) requireCodeOrRecovery(user, currentCode, ctx.organisationId());
        factor.setConfirmedAt(AppTime.now());
        factor.setLastUsedStep(step.getAsLong());
        factor.setLastUsedAt(AppTime.now());
        cs.save(factor);
        current.forEach(cs::delete);
        boolean firstFactor = !user.isMfaEnabled();
        user.setMfaEnabled(true);
        cs.save(user);
        List<String> codes = firstFactor || unusedRecoveryCodes(user.getId()) == 0 ? newRecoveryCodes(user.getId()) : null;
        // sessions started without the second factor end: every device signs in again with it
        tokens.revokeAllOf(user.getId());
        cs.flush();
        audit.record(ctx.organisationId(), user.getId(), current.isEmpty() ? "MFA_ENROLLED" : "MFA_REPLACED", "app_user",
                user.getId(), Map.of("type", "TOTP"));
        mailer.sendSecurityNotice(user.contactEmail(), user.getFullName(), current.isEmpty()
                ? "Two-factor authentication was turned on for your account."
                : "Your authenticator app was replaced; the old one no longer works.");
        return new TotpConfirmed(factor.getId(), codes, null);
    }

    /** New recovery codes (the old ones stop working); needs a recent sign-in and a current code. */
    @Transactional(noRollbackFor = ApiError.class)
    public RecoveryCodes regenerateRecoveryCodes(String code) {
        RequestContext ctx = RequestContext.requireRecentAuth();
        AppUser user = cs.getById(AppUser.class, ctx.userId());
        if (!user.isMfaEnabled()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Turn on two-factor authentication first.", "MFA_NOT_ENABLED");
        }
        requireCodeOrRecovery(user, code, ctx.organisationId());
        List<String> codes = newRecoveryCodes(user.getId());
        cs.flush();
        audit.record(ctx.organisationId(), user.getId(), "RECOVERY_CODES_REGENERATED", "app_user", user.getId(), null);
        mailer.sendSecurityNotice(user.contactEmail(), user.getFullName(), "New recovery codes were made for your account; the old ones no longer work.");
        return new RecoveryCodes(codes);
    }

    /**
     * Removes a factor; needs a recent sign-in and a current code. Removing the last confirmed factor turns 2FA off
     * and deletes the recovery codes.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public MfaStatus removeFactor(UUID factorId, String code) {
        RequestContext ctx = RequestContext.requireRecentAuth();
        AppUser user = cs.getById(AppUser.class, ctx.userId());
        MfaFactor factor = MfaFactor.query(cs.getEm())
                .where(MfaFactor._id, factorId)
                .andWhere(MfaFactor._userId, user.getId())
                .execute();
        if (factor == null) throw new ApiError(HttpStatus.NOT_FOUND, "Factor not found with id: " + factorId, "NOT_FOUND");
        // SMS and email codes are backups of the authenticator: removing the last authenticator turns 2FA off
        boolean lastAuthenticator = factor.isConfirmed() && factor.getType() == MfaFactor.Type.TOTP
                && confirmedFactors(user.getId(), MfaFactor.Type.TOTP) <= 1;
        if (lastAuthenticator && requiredByPolicy(user.getId())) {
            throw new ApiError(HttpStatus.CONFLICT, "An organisation you belong to requires two-factor authentication. "
                    + "Add another authenticator before removing this one.", "MFA_REQUIRED_BY_POLICY");
        }
        if (factor.isConfirmed()) requireCodeOrRecovery(user, code, ctx.organisationId());
        cs.delete(factor);
        cs.flush();
        if (lastAuthenticator || confirmedFactors(user.getId(), MfaFactor.Type.TOTP) == 0) {
            MfaFactor.query(cs.getEm()).where(MfaFactor._userId, user.getId()).list().forEach(cs::delete);
            RecoveryCode.query(cs.getEm()).where(RecoveryCode._userId, user.getId()).delete();
            if (user.isMfaEnabled()) {
                user.setMfaEnabled(false);
                cs.save(user);
            }
        }
        cs.flush();
        audit.record(ctx.organisationId(), user.getId(), "MFA_REMOVED", "app_user", user.getId(),
                Map.of("type", factor.getType().name(), "mfaEnabled", user.isMfaEnabled()));
        mailer.sendSecurityNotice(user.contactEmail(), user.getFullName(), user.isMfaEnabled()
                ? removedNotice(factor.getType()) : "Two-factor authentication was turned off for your account.");
        return status();
    }

    private static String removedNotice(MfaFactor.Type type) {
        return switch (type) {
            case TOTP -> "An authenticator was removed from your account.";
            case SMS -> "Text message sign-in codes were turned off for your account.";
            case EMAIL -> "Email sign-in codes were turned off for your account.";
        };
    }

    // ---- backup factors: SMS and email codes

    /**
     * Starts an SMS or email backup: sends a code to the verified phone or the contact email. Needs a recent sign-in
     * and a confirmed authenticator. Asking again resends to the same pending factor (within the send limits).
     */
    @Transactional(noRollbackFor = ApiError.class)
    public BackupSetup startBackup(MfaFactor.Type type) {
        RequestContext ctx = RequestContext.requireRecentAuth();
        AppUser user = cs.getById(AppUser.class, ctx.userId());
        if (confirmedFactors(user.getId(), MfaFactor.Type.TOTP) == 0) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Set up an authenticator app first: text and email codes are a backup to it.",
                    "AUTHENTICATOR_REQUIRED");
        }
        requireReachable(user, type);
        if (confirmedFactors(user.getId(), type) > 0) {
            throw new ApiError(HttpStatus.CONFLICT, "This backup is already on.", "FACTOR_EXISTS");
        }
        OneTimeCodes.lock(cs, "mfa-code:" + user.getId());
        MfaFactor factor = MfaFactor.query(cs.getEm())
                .where(MfaFactor._userId, user.getId())
                .andWhere(MfaFactor._type, type)
                .andWhereIsNull(MfaFactor._confirmedAt)
                .orderByDesc(MfaFactor._createdAt)
                .limit(1)
                .execute();
        if (factor == null) {
            factor = new MfaFactor();
            factor.setUserId(user.getId());
            factor.setType(type);
            cs.save(factor);
            cs.flush();
        }
        String code = issueCode(user, factor, MfaCode.Purpose.ENROL, null);
        if (type == MfaFactor.Type.SMS) texts.sendFactorCode(user.getPhoneE164(), code);
        else mailer.sendFactorCode(user.contactEmail(), user.getFullName(), code);
        return new BackupSetup(factor.getId(), type.name(), destination(user, type), OneTimeCodes.TTL.toSeconds(),
                OneTimeCodes.RESEND_AFTER.toSeconds());
    }

    /** Confirms an SMS or email backup with the code sent by {@link #startBackup}. */
    @Transactional(noRollbackFor = ApiError.class)
    public MfaStatus confirmBackup(MfaFactor.Type type, String code) {
        RequestContext ctx = RequestContext.requireRecentAuth();
        AppUser user = cs.getById(AppUser.class, ctx.userId());
        MfaFactor factor = MfaFactor.query(cs.getEm())
                .where(MfaFactor._userId, user.getId())
                .andWhere(MfaFactor._type, type)
                .andWhereIsNull(MfaFactor._confirmedAt)
                .orderByDesc(MfaFactor._createdAt)
                .limit(1)
                .execute();
        if (factor == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Ask for a code first.", "FACTOR_NOT_STARTED");
        MfaCode sent = MfaCode.query(cs.getEm())
                .where(MfaCode._factorId, factor.getId())
                .andWhere(MfaCode._purpose, MfaCode.Purpose.ENROL)
                .andWhereIsNull(MfaCode._usedAt)
                .andWhere(MfaCode._expiresAt, ">", AppTime.now())
                .andWhere(MfaCode._attempts, "<", OneTimeCodes.MAX_ATTEMPTS)
                .orderByDesc(MfaCode._createdAt)
                .limit(1)
                .forUpdate()
                .execute();
        if (sent == null) throw OneTimeCodes.expired();
        if (!OneTimeCodes.matches(sent.getCodeHash(), codeScope(sent), code)) {
            sent.setAttempts(sent.getAttempts() + 1);
            cs.save(sent);
            throw OneTimeCodes.wrong();
        }
        sent.setUsedAt(AppTime.now());
        cs.save(sent);
        factor.setConfirmedAt(AppTime.now());
        factor.setLastUsedAt(AppTime.now());
        cs.save(factor);
        cs.flush();
        audit.record(ctx.organisationId(), user.getId(), "MFA_ENROLLED", "app_user", user.getId(), Map.of("type", type.name()));
        mailer.sendSecurityNotice(user.contactEmail(), user.getFullName(), type == MfaFactor.Type.SMS
                ? "Text message sign-in codes were turned on for your account."
                : "Email sign-in codes were turned on for your account.");
        return status();
    }

    /**
     * Sends a sign-in code by SMS or email for an open challenge ({@code method} {@code sms} or {@code email}); the
     * code answers that challenge only. 400 {@code METHOD_NOT_AVAILABLE} when the person has no such backup.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public OneTimeCodes.Sent sendChallengeCode(String challengeId, String method) {
        MfaChallenge challenge = openChallenge(challengeId, true);
        AppUser user = cs.getById(AppUser.class, challenge.getUserId());
        OffsetDateTime now = AppTime.now();
        if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(now)) {
            throw new com.pointregister.exception.RateLimited("Too many failed sign-ins. Try again in a few minutes.",
                    Duration.between(now, user.getLockedUntil()).toSeconds());
        }
        MfaFactor.Type type = switch (method == null ? "" : method.trim().toLowerCase(Locale.ROOT)) {
            case "sms" -> MfaFactor.Type.SMS;
            case "email" -> MfaFactor.Type.EMAIL;
            default -> null;
        };
        MfaFactor factor = type == null ? null : MfaFactor.query(cs.getEm())
                .where(MfaFactor._userId, user.getId())
                .andWhere(MfaFactor._type, type)
                .andWhereIsNotNull(MfaFactor._confirmedAt)
                .limit(1)
                .execute();
        if (factor == null || (type == MfaFactor.Type.SMS && user.getPhoneVerifiedAt() == null)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "This way of signing in is not set up.", "METHOD_NOT_AVAILABLE");
        }
        if (type == MfaFactor.Type.SMS) texts.requireAvailable();
        OneTimeCodes.lock(cs, "mfa-code:" + user.getId());
        String code = issueCode(user, factor, MfaCode.Purpose.SIGN_IN, challenge.getId());
        if (type == MfaFactor.Type.SMS) texts.sendSignInCode(user.getPhoneE164(), code);
        else mailer.sendSignInCode(user.contactEmail(), user.getFullName(), code);
        return OneTimeCodes.sent(destination(user, type), OneTimeCodes.TTL);
    }

    /**
     * Within the send limits (per person, channel and purpose, counted on rows that outlive their factor), expires
     * the open codes of this purpose and channel and saves a new one.
     */
    private String issueCode(AppUser user, MfaFactor factor, MfaCode.Purpose purpose, UUID challengeId) {
        OffsetDateTime now = AppTime.now();
        List<MfaCode> recent = MfaCode.query(cs.getEm())
                .where(MfaCode._userId, user.getId())
                .andWhere(MfaCode._channel, factor.getType())
                .andWhere(MfaCode._purpose, purpose)
                .andWhere(MfaCode._createdAt, ">", now.minus(OneTimeCodes.WINDOW))
                .orderByDesc(MfaCode._createdAt)
                .list();
        OneTimeCodes.checkSend(recent.stream().map(MfaCode::getCreatedAt).toList());
        recent.stream().filter(c -> c.getUsedAt() == null && c.getExpiresAt().isAfter(now)).forEach(c -> {
            c.setExpiresAt(now);
            cs.save(c);
        });
        String code = OneTimeCodes.newCode();
        MfaCode row = new MfaCode();
        row.setUserId(user.getId());
        row.setFactorId(factor.getId());
        row.setChannel(factor.getType());
        row.setChallengeId(challengeId);
        row.setPurpose(purpose);
        row.setExpiresAt(now.plus(OneTimeCodes.TTL));
        // the id is part of the hash's scope, so it is assigned before hashing
        row.ensureId();
        row.setCodeHash(OneTimeCodes.hash(codeScope(row), code));
        cs.save(row);
        cs.flush();
        return code;
    }

    private static String codeScope(MfaCode code) {
        return "mfa:" + code.getPurpose() + ":" + code.getFactorId() + ":" + code.getId();
    }

    /** SMS needs a verified phone and a gateway; email needs a verified address. */
    private void requireReachable(AppUser user, MfaFactor.Type type) {
        if (type == MfaFactor.Type.SMS) {
            texts.requireAvailable();
            if (user.getPhoneVerifiedAt() == null || user.getPhoneE164() == null) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Verify your phone number first.", "PHONE_NOT_VERIFIED");
            }
        } else if (type == MfaFactor.Type.EMAIL) {
            boolean workEmail = user.getNotificationEmail() != null && user.getNotificationEmailVerifiedAt() != null;
            if (!workEmail && !user.isEmailVerified()) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Verify your email address first.", "EMAIL_NOT_VERIFIED");
            }
        } else {
            throw new IllegalArgumentException("not a backup factor: " + type);
        }
    }

    /** Where a factor's codes go, masked; null for the authenticator. */
    private static String destination(AppUser user, MfaFactor.Type type) {
        return switch (type) {
            case TOTP -> null;
            case SMS -> user.getPhoneE164() == null ? null : TextMessages.mask(user.getPhoneE164());
            case EMAIL -> maskEmail(user.contactEmail());
        };
    }

    /** kofi.mensah@example.com becomes k***@example.com. */
    static String maskEmail(String email) {
        if (email == null) return null;
        int at = email.indexOf('@');
        if (at <= 0) return "***";
        return email.charAt(0) + "***" + email.substring(at);
    }

    /**
     * Re-confirmation with a current authenticator or recovery code (a recovery code is used up). Wrong codes count
     * towards the account lock, as at sign-in. Returns the method used.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public String checkCurrentCode(AppUser user, String code, UUID organisationId) {
        try {
            return requireCodeOrRecovery(user, code, organisationId);
        } catch (ApiError wrong) {
            failures.countFailure(user, AppTime.now(), "mfa");
            throw wrong;
        }
    }

    // ---- the sign-in challenge

    /** A view of an issued challenge: the client sends {@code challengeId} back with a code. */
    public record Challenge(String challengeId, List<String> methods) {
    }

    /** Issues a challenge after the first factor; the sign-in lands in {@code organisationId} once it is answered. */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = com.pointregister.exception.ApiError.class)
    public Challenge challenge(AppUser user, UUID organisationId, List<String> firstFactor) {
        String token = JavaUtils.generateRandomToken();
        MfaChallenge challenge = new MfaChallenge();
        challenge.setTokenHash(JavaUtils.sha256(token));
        challenge.setUserId(user.getId());
        challenge.setOrganisationId(organisationId);
        challenge.setAmr(String.join(",", firstFactor));
        challenge.setExpiresAt(AppTime.now().plus(CHALLENGE_TTL));
        cs.save(challenge);
        return new Challenge(token, methods(user));
    }

    /** An open challenge: whose, and where the sign-in will land. */
    public record Pending(UUID userId, UUID organisationId) {
    }

    /** The open challenge for a token, without using it; 401 when it is unknown, expired, used or exhausted. */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true, noRollbackFor = ApiError.class)
    public Pending pending(String challengeId) {
        MfaChallenge challenge = openChallenge(challengeId, false);
        return new Pending(challenge.getUserId(), challenge.getOrganisationId());
    }

    /** The answered challenge: who signs in, where, and with which first factor. */
    public record Answered(UUID userId, UUID organisationId, List<String> firstFactor, String method) {
    }

    /**
     * Checks a challenge's code (an authenticator code, or a recovery code which is then used up). 401 for an
     * unknown, expired, used or exhausted challenge or a wrong code. Wrong codes count, so callers don't roll back.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public Answered answer(MfaVerifyRequest request) {
        MfaChallenge challenge = openChallenge(request.challengeId(), true);
        OffsetDateTime now = AppTime.now();
        AppUser user = cs.getById(AppUser.class, challenge.getUserId());
        if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(now)) {
            throw new com.pointregister.exception.RateLimited("Too many failed sign-ins. Try again in a few minutes.",
                    java.time.Duration.between(now, user.getLockedUntil()).toSeconds());
        }
        // the sign-in's organisation, for its audit entries
        TenantSession.bind(cs.getEm(), challenge.getOrganisationId(), user.getId());
        String method;
        try {
            method = requireCode(user, request.code(), request.recoveryCode(), challenge.getOrganisationId(), challenge.getId());
        } catch (ApiError wrong) {
            challenge.setAttempts(challenge.getAttempts() + 1);
            cs.save(challenge);
            // across challenges too: a known password must not allow unlimited guesses at the second factor
            failures.countFailure(user, now, "mfa");
            throw wrong;
        }
        challenge.setUsedAt(now);
        cs.save(challenge);
        user.setFailedLogins(0);
        user.setLockedUntil(null);
        cs.save(user);
        List<String> first = challenge.getAmr() == null || challenge.getAmr().isBlank()
                ? List.of() : Arrays.asList(challenge.getAmr().split(","));
        return new Answered(user.getId(), challenge.getOrganisationId(), first, method);
    }

    // ---- helpers

    /** The ways this person can answer a challenge: the authenticator, then backups, then recovery codes. */
    private List<String> methods(AppUser user) {
        List<String> methods = new ArrayList<>(List.of("totp"));
        if (confirmedFactors(user.getId(), MfaFactor.Type.SMS) > 0 && user.getPhoneVerifiedAt() != null) methods.add("sms");
        if (confirmedFactors(user.getId(), MfaFactor.Type.EMAIL) > 0) methods.add("email");
        if (unusedRecoveryCodes(user.getId()) > 0) methods.add("recovery_code");
        return methods;
    }

    private MfaChallenge openChallenge(String challengeId, boolean lock) {
        var query = MfaChallenge.query(cs.getEm())
                .where(MfaChallenge._tokenHash, JavaUtils.sha256(challengeId == null ? "" : challengeId.trim()));
        if (lock) query.forUpdate();
        MfaChallenge challenge = query.execute();
        if (challenge == null || challenge.getUsedAt() != null || !challenge.getExpiresAt().isAfter(AppTime.now())
                || challenge.getAttempts() >= MAX_CHALLENGE_ATTEMPTS) {
            throw new ApiError(HttpStatus.UNAUTHORIZED, "This sign-in has expired. Sign in again.", "MFA_CHALLENGE_INVALID");
        }
        return challenge;
    }

    /** A 6-digit authenticator code, or else a recovery code. */
    private String requireCodeOrRecovery(AppUser user, String input, UUID organisationId) {
        String value = input == null ? "" : input.replaceAll("\\s", "");
        boolean totp = value.matches("\\d{6}");
        return requireCode(user, totp ? value : null, totp ? null : value, organisationId, null);
    }

    /**
     * Accepts an authenticator code (not one already used), an unused recovery code (used up), or, while answering
     * {@code challengeId}, an SMS or email code sent for that challenge. Returns the method used; 400/401
     * {@code CODE_INVALID} otherwise.
     */
    private String requireCode(AppUser user, String code, String recoveryCode, UUID organisationId, UUID challengeId) {
        if (JavaUtils.trimToNull(recoveryCode) != null) {
            String hash = recoveryHash(recoveryCode);
            RecoveryCode match = RecoveryCode.query(cs.getEm())
                    .where(RecoveryCode._userId, user.getId())
                    .andWhere(RecoveryCode._codeHash, hash)
                    .andWhereIsNull(RecoveryCode._usedAt)
                    .execute();
            if (match == null) throw wrongCode();
            match.setUsedAt(AppTime.now());
            cs.save(match);
            audit.record(organisationId, user.getId(), "RECOVERY_CODE_USED", "app_user", user.getId(),
                    Map.of("left", unusedRecoveryCodes(user.getId()) - 1));
            return "recovery_code";
        }
        if (JavaUtils.trimToNull(code) == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Enter the code from your authenticator app.", "CODE_REQUIRED");
        }
        boolean unreadable = false;
        for (MfaFactor factor : MfaFactor.query(cs.getEm())
                .where(MfaFactor._userId, user.getId())
                .andWhere(MfaFactor._type, MfaFactor.Type.TOTP)
                .andWhereIsNotNull(MfaFactor._confirmedAt)
                .list()) {
            String secret = readable(factor);
            if (secret == null) {
                unreadable = true;
                continue;
            }
            OptionalLong step = Totp.verify(secret, code,
                    AppTime.now().toInstant(), factor.getLastUsedStep());
            if (step.isPresent()) {
                factor.setLastUsedStep(step.getAsLong());
                factor.setLastUsedAt(AppTime.now());
                cs.save(factor);
                return "totp";
            }
        }
        if (challengeId != null) {
            for (MfaCode sent : MfaCode.query(cs.getEm())
                    .where(MfaCode._challengeId, challengeId)
                    .andWhere(MfaCode._purpose, MfaCode.Purpose.SIGN_IN)
                    .andWhereIsNull(MfaCode._usedAt)
                    .andWhere(MfaCode._expiresAt, ">", AppTime.now())
                    .list()) {
                if (OneTimeCodes.matches(sent.getCodeHash(), codeScope(sent), code)) {
                    sent.setUsedAt(AppTime.now());
                    cs.save(sent);
                    MfaFactor factor = sent.getFactorId() == null ? null : cs.findById(MfaFactor.class, sent.getFactorId()).orElse(null);
                    if (factor == null || !factor.isConfirmed()) break;
                    factor.setLastUsedAt(AppTime.now());
                    cs.save(factor);
                    return factor.getType().name().toLowerCase(Locale.ROOT);
                }
            }
        }
        if (unreadable) {
            // still an ApiError, so the caller counts it towards the lock like any wrong code
            throw new ApiError(HttpStatus.UNAUTHORIZED, "Your authenticator app can no longer be checked. Use a recovery code, or ask an "
                    + "administrator to reset your two-step sign-in, then set the app up again.", "AUTHENTICATOR_UNREADABLE");
        }
        throw wrongCode();
    }

    /** The factor's secret, or null when it was stored under another key and cannot be read. */
    private String readable(MfaFactor factor) {
        try {
            return secrets.decrypt(factor.getSecretEncrypted());
        } catch (IllegalStateException e) {
            log.warn("An authenticator secret of factor {} cannot be decrypted with the current key", factor.getId());
            return null;
        }
    }

    private List<String> newRecoveryCodes(UUID userId) {
        RecoveryCode.query(cs.getEm()).where(RecoveryCode._userId, userId).delete();
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < RECOVERY_CODES; i++) {
            String code = JavaUtils.crockford(5) + "-" + JavaUtils.crockford(5);
            RecoveryCode row = new RecoveryCode();
            row.setUserId(userId);
            row.setCodeHash(recoveryHash(code));
            cs.save(row);
            codes.add(code);
        }
        return codes;
    }

    private long unusedRecoveryCodes(UUID userId) {
        return RecoveryCode.query(cs.getEm())
                .where(RecoveryCode._userId, userId)
                .andWhereIsNull(RecoveryCode._usedAt)
                .count();
    }

    /**
     * Whether any organisation the person is an active member of requires two-factor authentication for their role.
     * Their memberships and organisations are readable through the own_memberships and org_switcher policies.
     */
    private boolean requiredByPolicy(UUID userId) {
        Long count = cs.sql("""
                        SELECT count(*) FROM membership m JOIN organisation o ON o.id = m.organisation_id
                        WHERE m.user_id = :user AND m.status = 'ACTIVE' AND o.status = 'ACTIVE'
                          AND (o.mfa_policy = 'EVERYONE' OR (o.mfa_policy = 'ADMINS' AND m.role_code IN ('OWNER', 'ADMIN')))""")
                .param("user", userId)
                .scalar(Long.class);
        return count != null && count > 0;
    }

    private long confirmedFactors(UUID userId, MfaFactor.Type type) {
        return MfaFactor.query(cs.getEm())
                .where(MfaFactor._userId, userId)
                .andWhere(MfaFactor._type, type)
                .andWhereIsNotNull(MfaFactor._confirmedAt)
                .count();
    }

    /** Recovery codes compare without case, spaces or dashes. */
    static String recoveryHash(String code) {
        return JavaUtils.sha256("recovery:" + code.replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT));
    }

    private static ApiError wrongCode() {
        return new ApiError(HttpStatus.UNAUTHORIZED, "That code is not right. Try again.", "CODE_INVALID");
    }
}
