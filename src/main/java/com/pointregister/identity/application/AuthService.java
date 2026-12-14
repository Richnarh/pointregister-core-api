package com.pointregister.identity.application;

import com.pointregister.access.domain.Membership;
import com.pointregister.audit.application.AuditService;
import com.pointregister.config.TenantSession;
import com.pointregister.exception.ApiError;
import com.pointregister.exception.RateLimited;
import com.pointregister.factory.CrudService;
import com.pointregister.identity.api.AuthRecords.*;
import com.pointregister.identity.domain.AppUser;
import com.pointregister.identity.domain.EmailToken;
import com.pointregister.identity.domain.RefreshToken;
import com.pointregister.identity.domain.UserIdentity;
import com.pointregister.notification.Mailer;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrganisationService;
import com.pointregister.organisation.domain.Branch;
import com.pointregister.organisation.domain.Organisation;
import com.pointregister.reference.application.ReferenceService;
import com.pointregister.reference.domain.Role;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Sign-up, sign-in, refresh, sign-out, organisation switch and email verification.
 * <p>
 * These run in the system context (no tenant is bound when the transaction starts), so each one binds the
 * organisation and person it acts on with {@link TenantSession#bind} before touching tenant tables.
 */
@Service
public class AuthService implements MfaService.FailureCounter {
    /** The {@code amr} value of a session that passed two-factor authentication. */
    public static final String MFA = "mfa";
    /** A rotated refresh token presented again this soon is a retry, not a stolen copy. */
    static final Duration REFRESH_GRACE = Duration.ofSeconds(20);
    static final int MAX_FAILED_LOGINS = 10;
    static final Duration LOCK_DURATION = Duration.ofMinutes(15);
    static final Duration VERIFY_TTL = Duration.ofHours(24);
    static final int MAX_CODE_ATTEMPTS = 5;
    static final int MAX_EMAILS_PER_WINDOW = 3;
    static final Duration EMAIL_WINDOW = Duration.ofMinutes(15);

    private final CrudService cs;
    private final PasswordEncoder passwordEncoder;
    private final PasswordPolicy passwordPolicy;
    private final TokenService tokens;
    private final SessionViews sessions;
    private final OrganisationService organisations;
    private final BranchService branches;
    private final com.pointregister.access.application.MemberService members;
    private final ReferenceService reference;
    private final AuditService audit;
    private final Mailer mailer;
    private final MfaService mfa;
    private final com.pointregister.privacy.application.LegalAcceptances legal;
    private final com.pointregister.privacy.application.PrivacySettings privacy;
    /** Compared against when the email is unknown, so a wrong email takes as long as a wrong password. */
    private final String dummyHash;

    public AuthService(CrudService cs, PasswordEncoder passwordEncoder, PasswordPolicy passwordPolicy,
                       TokenService tokens, SessionViews sessions, OrganisationService organisations,
                       BranchService branches, ReferenceService reference, AuditService audit, Mailer mailer,
                       MfaService mfa, com.pointregister.access.application.MemberService members,
                       com.pointregister.privacy.application.LegalAcceptances legal,
                       com.pointregister.privacy.application.PrivacySettings privacy) {
        this.legal = legal;
        this.privacy = privacy;
        this.members = members;
        this.cs = cs;
        this.passwordEncoder = passwordEncoder;
        this.passwordPolicy = passwordPolicy;
        this.tokens = tokens;
        this.sessions = sessions;
        this.organisations = organisations;
        this.branches = branches;
        this.reference = reference;
        this.audit = audit;
        this.mailer = mailer;
        this.mfa = mfa;
        this.dummyHash = passwordEncoder.encode(JavaUtils.generateRandomToken());
    }

    /** The outcome of a sign-in: what the client gets, and the refresh token for its cookie. */
    public record SignedIn(AuthResponse response, String refreshToken) {
    }

    // ---- sign-up

    /**
     * Creates the person, their organisation (with a new code), a default Head office branch named after the
     * organisation, the Owner membership and an audit entry, in one transaction; then sends the verification email
     * and signs the person straight in.
     */
    @Transactional
    public SignedIn signup(SignupRequest request, HttpServletRequest http) {
        String email = normaliseEmail(request.email());
        passwordPolicy.check(request.password());
        String regionCode = checkRegion(request.regionCode());
        if (AppUser.query(cs.getEm()).where(AppUser._email, email).count() > 0) {
            throw new ApiError(HttpStatus.CONFLICT, "An account with this email already exists. Sign in instead.", "EMAIL_TAKEN");
        }
        var accepted = legal.check(request.acceptedLegal(), com.pointregister.privacy.application.LegalRules.AT_SIGNUP);
        AppUser user = createPasswordUser(email, request.fullName(), request.password(), false);
        Membership owner = startOrganisation(user, request.organisationName(), regionCode);
        recordAgreement(user, owner, accepted, request.marketingConsent());
        sendVerification(user);
        return signIn(user, owner, List.of("pwd"), AppTime.now().toInstant(), http);
    }

    /** The region code, upper-cased; 400 {@code REGION_INVALID} when it is not one of the 16 regions. */
    public String checkRegion(String regionCode) {
        String code = regionCode == null ? "" : regionCode.trim().toUpperCase(Locale.ROOT);
        if (!reference.regionExists(code)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose a valid region.", "REGION_INVALID");
        }
        return code;
    }

    /**
     * Creates a new organisation owned by {@code user}: the organisation (with a new code), a Head office branch named
     * after it, the Owner membership and an audit entry. Binds the new organisation as this transaction's tenant.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = com.pointregister.exception.ApiError.class)
    public Membership startOrganisation(AppUser user, String name, String regionCode) {
        UUID organisationId = JavaUtils.genId();
        UUID userId = user.getId();
        // the new organisation is this transaction's tenant from here on
        TenantSession.bind(cs.getEm(), organisationId, userId);

        String organisationName = name.trim();
        Organisation organisation = organisations.createForSignup(organisationId, organisationName, regionCode);

        // each module makes its own records: the branch tree's root, then the Owner's membership
        Branch head = branches.createHeadOffice(organisationId, organisationName, regionCode);
        Membership owner = members.createOwner(organisationId, userId, head.getId());
        cs.flush();

        audit.record(organisationId, userId, "ORGANISATION_CREATED", "organisation", organisation.getId(),
                Map.of("name", organisationName, "code", organisation.getCode(), "regionCode", regionCode));
        return owner;
    }

    /**
     * Records a new organisation's acceptance of the legal documents (the owner, for it) and the product-news choice.
     * The organisation and the person are bound ({@link #startOrganisation}).
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = com.pointregister.exception.ApiError.class)
    public void recordAgreement(AppUser user, Membership owner,
                                Map<com.pointregister.privacy.application.LegalRules.DocType, String> accepted, Boolean marketingConsent) {
        legal.recordAtSignup(user.getId(), owner.getOrganisationId(), accepted);
        privacy.recordAtSignup(user.getId(), Boolean.TRUE.equals(marketingConsent),
                com.pointregister.privacy.domain.PrivacySetting.Source.SIGNUP, owner.getOrganisationId());
    }

    // ---- sign-in

    @Transactional(noRollbackFor = ApiError.class)
    public SignedIn login(LoginRequest request, HttpServletRequest http) {
        String email = normaliseEmail(request.email());
        AppUser user = AppUser.query(cs.getEm()).where(AppUser._email, email).execute();
        OffsetDateTime now = AppTime.now();

        if (user == null || user.getPasswordHash() == null) {
            passwordEncoder.matches(request.password(), dummyHash);
            throw invalidCredentials();
        }
        if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(now)) {
            throw new RateLimited("Too many failed sign-ins. Try again in a few minutes.",
                    Duration.between(now, user.getLockedUntil()).toSeconds());
        }
        if (user.getStatus() == AppUser.Status.DISABLED) {
            passwordEncoder.matches(request.password(), dummyHash);
            throw invalidCredentials();
        }
        if (!passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            countFailure(user, now, "password");
            throw invalidCredentials();
        }
        // the failure count and lock are cleared when the sign-in completes (after the second factor, if any)
        Membership membership = chooseMembership(user);
        TenantSession.bind(cs.getEm(), membership.getOrganisationId(), user.getId());
        return signIn(user, membership, List.of("pwd"), now.toInstant(), http);
    }

    /**
     * The organisation a sign-in lands in: the one of the person's latest session if they are still an active member
     * there, otherwise the membership they joined first. Suspended organisations are skipped.
     */
    public Membership chooseMembership(AppUser user) {
        // memberships in every organisation are readable through the own_memberships policy once the user is bound
        TenantSession.bind(cs.getEm(), null, user.getId());
        List<Membership> memberships = Membership.query(cs.getEm())
                .where(Membership._userId, user.getId())
                .andWhere(Membership._status, Membership.Status.ACTIVE)
                .orderByAsc(Membership._joinedAt)
                .list();
        List<UUID> activeOrganisations = organisations.byIds(memberships.stream().map(Membership::getOrganisationId).toList())
                .stream().filter(o -> o.getStatus() == Organisation.Status.ACTIVE).map(Organisation::getId).toList();
        List<Membership> usable = memberships.stream().filter(m -> activeOrganisations.contains(m.getOrganisationId())).toList();
        if (usable.isEmpty()) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Your account is not part of an active organisation.", "NO_ORGANISATION");
        }
        RefreshToken latest = RefreshToken.query(cs.getEm())
                .where(RefreshToken._userId, user.getId())
                .orderByDesc(RefreshToken._createdAt)
                .limit(1)
                .execute();
        if (latest != null) {
            for (Membership m : usable) {
                if (m.getOrganisationId().equals(latest.getOrganisationId())) return m;
            }
        }
        return usable.getFirst();
    }

    // ---- second factor

    /**
     * Completes a two-step sign-in with an authenticator or recovery code. The membership chosen at the first step
     * must still be active, in an active organisation.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public SignedIn verifyMfa(com.pointregister.identity.api.MfaRecords.MfaVerifyRequest request, HttpServletRequest http) {
        // where the sign-in lands is checked before the challenge (and maybe a recovery code) is used up
        MfaService.Pending pending = mfa.pending(request.challengeId());
        AppUser user = cs.getById(AppUser.class, pending.userId());
        TenantSession.bind(cs.getEm(), pending.organisationId(), user.getId());
        Membership membership = activeMembership(pending.organisationId(), user.getId());
        Organisation organisation = cs.findById(Organisation.class, pending.organisationId()).orElse(null);
        if (membership == null || organisation == null || organisation.getStatus() != Organisation.Status.ACTIVE
                || user.getStatus() != AppUser.Status.ACTIVE) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Your account is not part of an active organisation.", "NO_ORGANISATION");
        }
        MfaService.Answered answered = mfa.answer(request);
        audit.record(answered.organisationId(), user.getId(), "MFA_VERIFIED", "app_user", user.getId(),
                Map.of("method", answered.method()));
        List<String> amr = new java.util.ArrayList<>(answered.firstFactor());
        amr.add(MFA);
        return signIn(user, membership, amr, AppTime.now().toInstant(), http);
    }

    // ---- re-confirmation

    /**
     * Re-confirms the signed-in person with their password or a current authenticator (or recovery) code, for the
     * sensitive actions that need a sign-in within {@code RequestContext.RECENT_AUTH}. Returns a new access token with
     * a fresh sign-in time; the session's refresh token takes it too, so a refresh within the window keeps it. Wrong
     * answers count towards the account lock; the count is not cleared here (only a completed sign-in clears it).
     * <p>
     * It needs the live session behind the access token (its refresh cookie, this person and organisation, not
     * revoked or expired): an access token alone cannot be extended, so signing out still ends a session. The sign-in
     * methods come from that session, never from the access token. 401 {@code SESSION_ENDED} without one.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public AuthResponse reconfirm(com.pointregister.identity.api.AuthRecords.ReconfirmRequest request, String rawRefreshToken) {
        com.pointregister.utils.RequestContext ctx = com.pointregister.utils.RequestContext.current();
        AppUser user = cs.getById(AppUser.class, ctx.userId());
        OffsetDateTime now = AppTime.now();
        if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(now)) {
            throw new RateLimited("Too many failed attempts. Try again in a few minutes.", Duration.between(now, user.getLockedUntil()).toSeconds());
        }
        RefreshToken session = liveSession(rawRefreshToken, user.getId(), ctx.organisationId());
        String password = request.password() == null || request.password().isEmpty() ? null : request.password();
        String code = JavaUtils.trimToNull(request.code());
        List<String> amr = new java.util.ArrayList<>(amrOf(session));
        String method;
        if (password != null) {
            if (user.getPasswordHash() == null) {
                passwordEncoder.matches(password, dummyHash);
                throw new ApiError(HttpStatus.BAD_REQUEST, "Your account has no password. Confirm with a code from your authenticator app.",
                        "PASSWORD_NOT_SET");
            }
            if (!passwordEncoder.matches(password, user.getPasswordHash())) {
                countFailure(user, now, "reconfirm");
                throw new ApiError(HttpStatus.UNAUTHORIZED, "The password is not right.", "INVALID_PASSWORD");
            }
            method = "pwd";
            if (!amr.contains("pwd")) amr.add("pwd");
        } else if (code != null) {
            if (!user.isMfaEnabled()) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Two-factor authentication is not on. Confirm with your password.", "MFA_NOT_ENABLED");
            }
            method = mfa.checkCurrentCode(user, code, ctx.organisationId());
            if (!amr.contains(MFA)) amr.add(MFA);
        } else {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Enter your password or a code from your authenticator app.", "REAUTH_METHOD_REQUIRED");
        }
        Membership membership = cs.getById(Membership.class, ctx.membershipId());
        Instant authTime = now.toInstant();
        String access = tokens.accessOnly(membership, amr, authTime, session.getFamilyId());
        session.setAuthTime(now);
        session.setAmr(String.join(",", amr));
        cs.save(session);
        cs.flush();
        audit.record(ctx.organisationId(), user.getId(), "REAUTHENTICATED", "app_user", user.getId(), Map.of("method", method));
        return AuthResponse.signedIn(access, tokens.accessTokenSeconds(), sessions.build(user, membership));
    }

    /**
     * The session's current refresh token, locked: the cookie's token, or the family's newest one when the cookie
     * was just rotated (within the refresh grace window, as two tabs may race). 401 {@code SESSION_ENDED} otherwise.
     */
    private RefreshToken liveSession(String rawRefreshToken, UUID userId, UUID organisationId) {
        RefreshToken token = rawRefreshToken == null ? null : RefreshToken.query(cs.getEm())
                .where(RefreshToken._tokenHash, JavaUtils.sha256(rawRefreshToken))
                .forUpdate()
                .execute();
        OffsetDateTime now = AppTime.now();
        if (token != null && token.getRevokedAt() != null && token.getReplacedById() != null
                && token.getRevokedAt().isAfter(now.minus(REFRESH_GRACE))) {
            token = tokens.activeHead(token.getFamilyId());
        }
        if (token == null || !token.isActive(now) || !token.getUserId().equals(userId) || !token.getOrganisationId().equals(organisationId)) {
            throw new ApiError(HttpStatus.UNAUTHORIZED, "Your session has ended. Sign in again.", "SESSION_ENDED");
        }
        return token;
    }

    // ---- refresh, sign-out, switch

    /** Rotates the refresh token and issues a new access token, with the membership's current role. */
    @Transactional(noRollbackFor = ApiError.class)
    public SignedIn refresh(String rawRefreshToken, HttpServletRequest http) {
        RefreshToken token = tokens.lockForRotation(rawRefreshToken);
        TenantSession.bind(cs.getEm(), token.getOrganisationId(), token.getUserId());
        if (token.getRevokedAt() != null && token.getReplacedById() != null
                && token.getRevokedAt().isAfter(AppTime.now().minus(REFRESH_GRACE))) {
            // a retry of a refresh that just happened (two tabs restoring at once, a lost response) from the same
            // browser: not theft. It gets an access token only; the cookie, already the family's current token from
            // the first refresh, is left as it is, so the order the responses arrive in cannot matter.
            RefreshToken head = tokens.activeHead(token.getFamilyId());
            if (head != null && sameBrowser(token, http)) {
                Refreshable r = refreshable(head);
                audit.record(head.getOrganisationId(), head.getUserId(), "REFRESH_RETRY", "app_user", head.getUserId(), null);
                String access = tokens.accessOnly(r.membership(), amrOf(head), head.getAuthTime().toInstant(), head.getFamilyId());
                cs.flush();
                return new SignedIn(AuthResponse.signedIn(access, tokens.accessTokenSeconds(), sessions.build(r.user(), r.membership())), null);
            }
        }
        if (token.getRevokedAt() != null) {
            if (token.getReplacedById() != null) {
                // an already-rotated token came back: it was copied, so end every session of this sign-in
                tokens.revokeFamily(token.getFamilyId());
                audit.record(token.getOrganisationId(), token.getUserId(), "REFRESH_TOKEN_REUSED", "app_user", token.getUserId(), null);
            }
            throw new ApiError(HttpStatus.UNAUTHORIZED, "Your session has ended. Sign in again.", "REFRESH_INVALID");
        }
        if (!token.getExpiresAt().isAfter(AppTime.now())) {
            throw new ApiError(HttpStatus.UNAUTHORIZED, "Your session has ended. Sign in again.", "REFRESH_INVALID");
        }
        Refreshable r = refreshable(token);
        TokenService.Issued issued = tokens.rotate(token, r.membership(), http);
        cs.flush();
        return new SignedIn(response(issued, sessions.build(r.user(), r.membership())), issued.refreshToken());
    }

    private record Refreshable(AppUser user, Membership membership) {
    }

    /** The person and membership a live refresh token may still refresh; ends the family (401) otherwise. */
    private Refreshable refreshable(RefreshToken token) {
        AppUser user = cs.getById(AppUser.class, token.getUserId());
        Membership membership = activeMembership(token.getOrganisationId(), user.getId());
        if (user.getStatus() != AppUser.Status.ACTIVE || membership == null) {
            tokens.revokeFamily(token.getFamilyId());
            throw new ApiError(HttpStatus.UNAUTHORIZED, "Your session has ended. Sign in again.", "REFRESH_INVALID");
        }
        if (policyCovers(membership) && !amrOf(token).contains(MFA)) {
            tokens.revokeFamily(token.getFamilyId());
            throw user.isMfaEnabled()
                    ? new ApiError(HttpStatus.UNAUTHORIZED, "Your organisation requires two-factor authentication. Sign in again.", "MFA_REQUIRED")
                    : new ApiError(HttpStatus.UNAUTHORIZED, "Your organisation requires two-factor authentication. Sign in again to set it up.",
                    "MFA_ENROLMENT_REQUIRED");
        }
        return new Refreshable(user, membership);
    }

    /** The retry comes from the browser the rotated token was issued to (same user agent). */
    private static boolean sameBrowser(RefreshToken token, HttpServletRequest http) {
        String agent = http.getHeader("User-Agent");
        String stored = token.getUserAgent();
        if (agent != null && agent.length() > 512) agent = agent.substring(0, 512);
        return stored != null && stored.equals(agent);
    }

    /** Revokes the session the refresh cookie belongs to (its whole family). */
    @Transactional
    public void logout(String rawRefreshToken) {
        if (rawRefreshToken == null) return;
        RefreshToken token = RefreshToken.query(cs.getEm())
                .where(RefreshToken._tokenHash, JavaUtils.sha256(rawRefreshToken))
                .execute();
        if (token != null) tokens.revokeFamily(token.getFamilyId());
    }

    /**
     * Tokens for another organisation the person belongs to. Runs in the system context (see
     * {@link com.pointregister.config.SystemContext}); the current session's refresh token, when its cookie came
     * along, is rotated into the new organisation so the sign-in stays one session.
     */
    @Transactional
    public SignedIn switchOrganisation(UUID userId, UUID organisationId, List<String> amr, Instant authTime, UUID sessionId,
                                       String rawRefreshToken, HttpServletRequest http) {
        TenantSession.bind(cs.getEm(), organisationId, userId);
        Organisation organisation = cs.findById(Organisation.class, organisationId).orElse(null);
        Membership membership = activeMembership(organisationId, userId);
        if (organisation == null || membership == null) {
            // not a member: the same answer as an organisation that does not exist
            throw new ApiError(HttpStatus.NOT_FOUND, "Organisation not found", "NOT_FOUND");
        }
        if (organisation.getStatus() != Organisation.Status.ACTIVE) {
            throw new ApiError(HttpStatus.FORBIDDEN, "This organisation is suspended.", "ORGANISATION_SUSPENDED");
        }
        AppUser user = cs.getById(AppUser.class, userId);
        if (organisation.getMfaPolicy().covers(membership.getRoleCode()) && !amr.contains(MFA)) {
            if (user.isMfaEnabled()) {
                // the session did not pass 2FA: answer a challenge for the new organisation first
                MfaService.Challenge challenge = mfa.challenge(user, organisationId, amr);
                cs.flush();
                return new SignedIn(AuthResponse.mfaChallenge(challenge.challengeId(), challenge.methods()), null);
            }
            // set-up needs a recent sign-in; an older session signs in again instead
            if (authTime == null || authTime.isBefore(AppTime.now().toInstant().minus(com.pointregister.utils.RequestContext.RECENT_AUTH))) {
                throw new ApiError(HttpStatus.UNAUTHORIZED, "This organisation requires two-factor authentication. Sign in again to set it up.",
                        "REAUTH_REQUIRED");
            }
            audit.record(organisationId, userId, "ORGANISATION_SWITCHED", "organisation", organisationId, Map.of("mfaEnrolment", true));
            return enrolOnly(membership, amr, authTime);
        }
        TokenService.Issued issued = null;
        if (rawRefreshToken != null) {
            RefreshToken current = RefreshToken.query(cs.getEm())
                    .where(RefreshToken._tokenHash, JavaUtils.sha256(rawRefreshToken))
                    .forUpdate()
                    .execute();
            if (current != null && current.getUserId().equals(userId) && current.isActive(AppTime.now())) {
                issued = tokens.rotate(current, membership, http);
            }
        }
        // a token that names its session moves that session, never starts another: a session ended (a revoked
        // device) cannot be continued under a new one by switching without the cookie
        if (issued == null && sessionId != null) {
            RefreshToken head = tokens.activeHead(sessionId);
            if (head == null || !head.getUserId().equals(userId)) {
                throw new ApiError(HttpStatus.UNAUTHORIZED, "Your session has ended. Sign in again.", "SESSION_ENDED");
            }
            issued = tokens.rotate(head, membership, http);
        }
        if (issued == null) issued = tokens.start(membership, amr, authTime == null ? AppTime.now().toInstant() : authTime, http);
        audit.record(organisationId, userId, "ORGANISATION_SWITCHED", "organisation", organisationId, null);
        cs.flush();
        return new SignedIn(response(issued, sessions.build(user, membership)), issued.refreshToken());
    }

    // ---- email verification

    /** Confirms the email with the 6-digit code or the link token. */
    @Transactional(noRollbackFor = ApiError.class)
    public void verifyEmail(UUID userId, VerifyEmailRequest request) {
        AppUser user = cs.getById(AppUser.class, userId);
        if (user.isEmailVerified()) return;
        OffsetDateTime now = AppTime.now();
        if (JavaUtils.trimToNull(request.token()) != null) {
            EmailToken token = EmailToken.query(cs.getEm())
                    .where(EmailToken._tokenHash, JavaUtils.sha256(request.token().trim()))
                    .andWhere(EmailToken._purpose, EmailToken.Purpose.VERIFY)
                    .execute();
            if (token == null || !token.getUserId().equals(userId) || !token.isUsable(now)) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "This link is no longer valid. Ask for a new one.", "CODE_INVALID");
            }
            markVerified(user, token, now);
            return;
        }
        String code = JavaUtils.trimToNull(request.code());
        if (code == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Enter the code from the email.", "CODE_REQUIRED");
        }
        EmailToken token = EmailToken.query(cs.getEm())
                .where(EmailToken._userId, userId)
                .andWhere(EmailToken._purpose, EmailToken.Purpose.VERIFY)
                .andWhereIsNull(EmailToken._usedAt)
                .andWhere(EmailToken._expiresAt, ">", now)
                .orderByDesc(EmailToken._createdAt)
                .limit(1)
                .execute();
        if (token == null || token.getAttempts() >= MAX_CODE_ATTEMPTS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "This code is no longer valid. Ask for a new one.", "CODE_INVALID");
        }
        if (!JavaUtils.constantTimeEquals(token.getCodeHash(), codeHash(token.getId(), code))) {
            token.setAttempts(token.getAttempts() + 1);
            cs.save(token);
            throw new ApiError(HttpStatus.BAD_REQUEST, "That code is not right. Check the email and try again.", "CODE_INVALID");
        }
        markVerified(user, token, now);
    }

    @Transactional
    public void resendVerification(UUID userId) {
        AppUser user = cs.getById(AppUser.class, userId);
        if (user.isEmailVerified()) return;
        long recent = EmailToken.query(cs.getEm())
                .where(EmailToken._userId, userId)
                .andWhere(EmailToken._purpose, EmailToken.Purpose.VERIFY)
                .andWhere(EmailToken._createdAt, ">", AppTime.now().minus(EMAIL_WINDOW))
                .count();
        if (recent >= MAX_EMAILS_PER_WINDOW) {
            throw new RateLimited("You've asked for several codes. Wait a few minutes and try again.", EMAIL_WINDOW.toSeconds());
        }
        sendVerification(user);
    }

    private void markVerified(AppUser user, EmailToken token, OffsetDateTime now) {
        token.setUsedAt(now);
        cs.save(token);
        user.setEmailVerifiedAt(now);
        cs.save(user);
        // other outstanding verification codes stop working
        cs.sql("UPDATE email_token SET used_at = now(), updated_at = now(), version = version + 1 "
                        + "WHERE user_id = :user AND purpose = 'VERIFY' AND used_at IS NULL")
                .param("user", user.getId())
                .update();
    }

    private void sendVerification(AppUser user) {
        String code = JavaUtils.getOtp();
        String link = JavaUtils.generateRandomToken();
        EmailToken token = new EmailToken();
        UUID id = token.ensureId();
        token.setUserId(user.getId());
        token.setPurpose(EmailToken.Purpose.VERIFY);
        token.setTokenHash(JavaUtils.sha256(link));
        token.setCodeHash(codeHash(id, code));
        token.setExpiresAt(AppTime.now().plus(VERIFY_TTL));
        cs.save(token);
        mailer.sendEmailVerification(user.getEmail(), user.getFullName(), code, link);
    }

    // ---- used by other modules (invitations)

    /** The person with this email, if they have an account (any letter case). */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true, noRollbackFor = com.pointregister.exception.ApiError.class)
    public AppUser findUser(String email) {
        return AppUser.query(cs.getEm()).where(AppUser._email, normaliseEmail(email)).execute();
    }

    /**
     * Creates a person who signs in with a password (after the password policy). {@code emailVerified} is true when
     * they proved the address already, e.g. by opening an invitation link sent to it.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public AppUser createPasswordUser(String email, String fullName, String password, boolean emailVerified) {
        passwordPolicy.check(password);
        AppUser user = new AppUser();
        UUID userId = user.ensureId();
        user.setEmail(normaliseEmail(email));
        user.setFullName(JavaUtils.trimToNull(fullName));
        user.setPasswordHash(passwordEncoder.encode(password));
        if (emailVerified) user.setEmailVerifiedAt(AppTime.now());
        cs.save(user);

        UserIdentity identity = new UserIdentity();
        identity.setUserId(userId);
        identity.setProvider(UserIdentity.Provider.PASSWORD);
        identity.setProviderSubject(userId.toString());
        identity.setProviderEmail(user.getEmail());
        cs.save(identity);
        cs.flush();
        return user;
    }

    /** The person proved they hold the address (an emailed invitation, a provider's verified email): it is verified. */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void markEmailVerified(AppUser user) {
        if (user.isEmailVerified()) return;
        user.setEmailVerifiedAt(AppTime.now());
        cs.save(user);
    }

    /**
     * Confirms an existing person's password, with the same lockout as sign-in. Throws 401 on a wrong password
     * (the failure is counted, so callers use {@code noRollbackFor = ApiError.class}).
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void confirmPassword(AppUser user, String password) {
        OffsetDateTime now = AppTime.now();
        if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(now)) {
            throw new RateLimited("Too many failed sign-ins. Try again in a few minutes.",
                    Duration.between(now, user.getLockedUntil()).toSeconds());
        }
        if (user.getPasswordHash() == null || user.getStatus() == AppUser.Status.DISABLED
                || !passwordEncoder.matches(password, user.getPasswordHash())) {
            if (user.getPasswordHash() != null) {
                countFailure(user, now, "password");
            }
            throw invalidCredentials();
        }
        if (!user.isMfaEnabled()) {
            user.setFailedLogins(0);
            user.setLockedUntil(null);
            cs.save(user);
        }
    }

    /** Signs a person in to the membership's organisation (bound in this transaction): tokens and session view. */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = com.pointregister.exception.ApiError.class)
    public SignedIn signInTo(AppUser user, Membership membership, HttpServletRequest http) {
        return signInTo(user, membership, List.of("pwd"), http);
    }

    /** As {@link #signInTo(AppUser, Membership, HttpServletRequest)}, with the sign-in methods ({@code google}, ...). */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = com.pointregister.exception.ApiError.class)
    public SignedIn signInTo(AppUser user, Membership membership, List<String> amr, HttpServletRequest http) {
        TenantSession.bind(cs.getEm(), membership.getOrganisationId(), user.getId());
        return signIn(user, membership, amr, AppTime.now().toInstant(), http);
    }

    /**
     * Signs in a person who proved who they are another way (Google, Apple): to the organisation of their latest
     * session, as with a password sign-in, recording it in that organisation's audit log.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = com.pointregister.exception.ApiError.class)
    public SignedIn signInWith(AppUser user, List<String> amr, HttpServletRequest http) {
        Membership membership = chooseMembership(user);
        return signInTo(user, membership, amr, http);
    }

    /** Records a successful sign-in on the user and in the organisation's audit log. */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = com.pointregister.exception.ApiError.class)
    public void recordSignIn(AppUser user, Membership membership, String method) {
        user.setFailedLogins(0);
        user.setLockedUntil(null);
        user.setLastLoginAt(AppTime.now());
        cs.save(user);
        TenantSession.bind(cs.getEm(), membership.getOrganisationId(), user.getId());
        audit.record(membership.getOrganisationId(), user.getId(), "SIGN_IN", "app_user", user.getId(), Map.of("method", method));
    }

    // ---- helpers

    /**
     * Counts a failed sign-in towards the lock (10 failures, 15 minutes) and writes the security events: a failed
     * sign-in, and the lock when it happens, in every organisation of the person.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void countFailure(AppUser user, OffsetDateTime now, String method) {
        int failures = user.getFailedLogins() + 1;
        boolean locked = failures >= MAX_FAILED_LOGINS;
        if (locked) {
            user.setFailedLogins(0);
            user.setLockedUntil(now.plus(LOCK_DURATION));
        } else {
            user.setFailedLogins(failures);
        }
        cs.save(user);
        cs.flush();
        audit.recordForUser(user.getId(), "SIGN_IN_FAILED", Map.of("method", method));
        if (locked) audit.recordForUser(user.getId(), "ACCOUNT_LOCKED", Map.of("minutes", LOCK_DURATION.toMinutes()));
    }

    /**
     * Every sign-in ends here, whatever proved the first factor (password, Google, Apple, a link confirmation, an
     * accepted invitation). A person with two-factor authentication gets a challenge instead of tokens, and only
     * {@link #verifyMfa} completes the sign-in.
     */
    private SignedIn signIn(AppUser user, Membership membership, List<String> amr, Instant authTime, HttpServletRequest http) {
        if (user.isMfaEnabled() && !amr.contains(MFA)) {
            OffsetDateTime now = AppTime.now();
            if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(now)) {
                // wrong second-factor codes count towards the same lock as wrong passwords
                throw new RateLimited("Too many failed sign-ins. Try again in a few minutes.",
                        Duration.between(now, user.getLockedUntil()).toSeconds());
            }
            MfaService.Challenge challenge = mfa.challenge(user, membership.getOrganisationId(), amr);
            cs.flush();
            return new SignedIn(AuthResponse.mfaChallenge(challenge.challengeId(), challenge.methods()), null);
        }
        if (!user.isMfaEnabled() && policyCovers(membership)) {
            // the organisation requires 2FA and the person has none: they may only set it up (no refresh token)
            return enrolOnly(membership, amr, authTime);
        }
        recordSignIn(user, membership, String.join(",", amr));
        TokenService.Issued issued = tokens.start(membership, amr, authTime, http);
        cs.flush();
        return new SignedIn(response(issued, sessions.build(user, membership)), issued.refreshToken());
    }

    private static List<String> amrOf(RefreshToken token) {
        return token.getAmr() == null || token.getAmr().isBlank() ? List.of() : java.util.Arrays.asList(token.getAmr().split(","));
    }

    /** What confirming an authenticator returns, and the refresh token when it completed a held sign-in. */
    public record EnrolmentResult(com.pointregister.identity.api.MfaRecords.TotpConfirmed confirmed, String refreshToken) {
    }

    /**
     * Confirms an authenticator; with an enrol-only token (a sign-in held by the organisation's 2FA policy) the same
     * transaction completes the sign-in, so the recovery codes and the tokens come back together or not at all.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public EnrolmentResult confirmTotp(com.pointregister.identity.api.MfaRecords.ConfirmTotpRequest request, HttpServletRequest http) {
        var confirmed = mfa.confirmTotp(request.code(), request.currentCode());
        com.pointregister.utils.RequestContext ctx = com.pointregister.utils.RequestContext.current();
        if (!ctx.enrolOnly()) return new EnrolmentResult(confirmed, null);
        SignedIn signedIn = completeEnrolment(ctx, http);
        return new EnrolmentResult(new com.pointregister.identity.api.MfaRecords.TotpConfirmed(
                confirmed.factorId(), confirmed.recoveryCodes(), signedIn.response()), signedIn.refreshToken());
    }

    /** Whether the membership's organisation requires two-factor authentication for its role. */
    boolean policyCovers(Membership membership) {
        Organisation organisation = cs.findById(Organisation.class, membership.getOrganisationId()).orElse(null);
        return organisation != null && organisation.getMfaPolicy().covers(membership.getRoleCode());
    }

    private SignedIn enrolOnly(Membership membership, List<String> amr, Instant authTime) {
        return new SignedIn(AuthResponse.enrolOnly(tokens.enrolOnly(membership, amr, authTime), tokens.accessTokenSeconds()), null);
    }

    /**
     * Completes a sign-in that was held for enrolment, once the person has just confirmed an authenticator with an
     * enrol-only token: the first factor came from that sign-in, the second from the confirmation.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, noRollbackFor = com.pointregister.exception.ApiError.class)
    SignedIn completeEnrolment(com.pointregister.utils.RequestContext ctx, HttpServletRequest http) {
        if (!ctx.enrolOnly()) throw new IllegalStateException("not an enrol-only session");
        AppUser user = cs.getById(AppUser.class, ctx.userId());
        Membership membership = activeMembership(ctx.organisationId(), ctx.userId());
        if (membership == null || !user.isMfaEnabled()) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Your account is not part of an active organisation.", "NO_ORGANISATION");
        }
        List<String> amr = new java.util.ArrayList<>(ctx.amr());
        if (!amr.contains(MFA)) amr.add(MFA);
        return signIn(user, membership, amr, ctx.authTime() == null ? AppTime.now().toInstant() : ctx.authTime(), http);
    }

    private Membership activeMembership(UUID organisationId, UUID userId) {
        Membership membership = Membership.query(cs.getEm())
                .where(Membership._organisationId, organisationId)
                .andWhere(Membership._userId, userId)
                .execute();
        return membership != null && membership.isActive() ? membership : null;
    }

    private static AuthResponse response(TokenService.Issued issued, SessionView session) {
        return AuthResponse.signedIn(issued.accessToken(), issued.expiresIn(), session);
    }

    private static String codeHash(UUID tokenId, String code) {
        return JavaUtils.sha256(tokenId + ":" + code);
    }

    static String normaliseEmail(String email) {
        return email == null ? null : email.trim().toLowerCase(Locale.ROOT);
    }

    private static ApiError invalidCredentials() {
        return new ApiError(HttpStatus.UNAUTHORIZED, "The email or password is not right.", "INVALID_CREDENTIALS");
    }
}
