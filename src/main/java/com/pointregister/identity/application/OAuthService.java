package com.pointregister.identity.application;

import com.pointregister.access.domain.Membership;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.identity.api.AuthRecords.*;
import com.pointregister.identity.application.IdTokenVerifier.VerifiedIdentity;
import com.pointregister.identity.domain.AppUser;
import com.pointregister.identity.domain.EmailToken;
import com.pointregister.identity.domain.UserIdentity;
import com.pointregister.notification.Mailer;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.JavaUtils;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Sign-in and sign-up with Google or Apple. After the ID token checks out:
 * <ul>
 *   <li>a known identity (provider and subject) signs straight in;</li>
 *   <li>an email that belongs to an existing account answers {@code LINK_REQUIRED}: the person confirms with their
 *       password or an emailed code ({@link #confirmLink}), then the identity is linked;</li>
 *   <li>a new person without an organisation name answers {@code SIGNUP_DETAILS_REQUIRED}; with one, a new
 *       organisation is created as with email sign-up.</li>
 * </ul>
 * Linking never happens on the email match alone: an ID token for the same address must not take over an account.
 */
@Service
public class OAuthService {
    static final String LINK_TOKEN = "link";
    static final Duration LINK_TTL = Duration.ofMinutes(10);
    static final int MAX_LINK_CODES_PER_WINDOW = 3;
    static final Duration LINK_CODE_WINDOW = Duration.ofMinutes(15);
    static final int MAX_CODE_ATTEMPTS = 5;

    private final CrudService cs;
    private final IdTokenVerifier verifier;
    private final AuthService auth;
    private final JwtService jwt;
    private final Mailer mailer;

    private final com.pointregister.privacy.application.LegalAcceptances legal;

    public OAuthService(CrudService cs, IdTokenVerifier verifier, AuthService auth, JwtService jwt, Mailer mailer,
                        com.pointregister.privacy.application.LegalAcceptances legal) {
        this.legal = legal;
        this.cs = cs;
        this.verifier = verifier;
        this.auth = auth;
        this.jwt = jwt;
        this.mailer = mailer;
    }

    @Transactional(noRollbackFor = ApiError.class)
    public OAuthResult signIn(UserIdentity.Provider provider, OAuthRequest request, HttpServletRequest http) {
        String binding = com.pointregister.config.AuthCookies.readNonceBinding(http);
        VerifiedIdentity id = verifier.verify(provider, request.idToken(), request.nonce(), binding);
        List<String> amr = List.of(amr(provider));

        UserIdentity known = findIdentity(provider, id.subject());
        if (known != null) {
            AppUser user = cs.getById(AppUser.class, known.getUserId());
            requireUsable(user);
            verifier.useNonce(request.nonce(), binding);
            return signedIn(auth.signInWith(user, amr, http));
        }

        AppUser existing = auth.findUser(id.email());
        if (existing != null) {
            requireUsable(existing);
            verifier.useNonce(request.nonce(), binding);
            return linkRequired(existing, id);
        }

        if (JavaUtils.trimToNull(request.organisationName()) == null || JavaUtils.trimToNull(request.regionCode()) == null) {
            return new OAuthResult(OAuthOutcome.SIGNUP_DETAILS_REQUIRED, null, null, id.email(), null,
                    JavaUtils.trimToNull(request.fullName()) != null ? request.fullName().trim() : id.name(), null);
        }
        String region = auth.checkRegion(request.regionCode());
        var accepted = legal.check(request.acceptedLegal(), com.pointregister.privacy.application.LegalRules.AT_SIGNUP);
        verifier.useNonce(request.nonce(), binding);
        AppUser user = createUser(id, request.fullName());
        Membership owner = auth.startOrganisation(user, request.organisationName(), region);
        auth.recordAgreement(user, owner, accepted, request.marketingConsent());
        return signedIn(auth.signInTo(user, owner, amr, http));
    }

    /** Links the identity in the link token to its account, after the password or the emailed code, and signs in. */
    @Transactional(noRollbackFor = ApiError.class)
    public OAuthResult confirmLink(LinkConfirmRequest request, HttpServletRequest http) {
        Claims claims;
        try {
            claims = jwt.parseStep(request.linkToken(), LINK_TOKEN);
        } catch (JwtException | IllegalArgumentException e) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "This sign-in has expired. Start again.", "LINK_INVALID");
        }
        AppUser user = cs.getById(AppUser.class, UUID.fromString(claims.getSubject()));
        requireUsable(user);
        UserIdentity.Provider provider = UserIdentity.Provider.valueOf(claims.get("provider", String.class));

        if (JavaUtils.trimToNull(request.password()) != null) {
            auth.confirmPassword(user, request.password());
        } else if (JavaUtils.trimToNull(request.code()) != null) {
            checkLinkCode(user, claims.get("lid", String.class), request.code().trim());
        } else {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Enter your password or the code we emailed you.", "CODE_REQUIRED");
        }

        String subject = claims.get("psub", String.class);
        UserIdentity identity = findIdentity(provider, subject);
        if (identity != null && !identity.getUserId().equals(user.getId())) {
            throw new ApiError(HttpStatus.CONFLICT, "This " + IdTokenVerifier.display(provider) + " account is linked to someone else.", "IDENTITY_TAKEN");
        }
        if (identity == null) {
            identity = new UserIdentity();
            identity.setUserId(user.getId());
            identity.setProvider(provider);
            identity.setProviderSubject(subject);
            identity.setProviderEmail(claims.get("pemail", String.class));
            identity.setPrivateRelay(Boolean.TRUE.equals(claims.get("relay", Boolean.class)));
            cs.save(identity);
        }
        // the provider has verified this address, which is the account's own
        if (!user.isEmailVerified()) user.setEmailVerifiedAt(AppTime.now());
        cs.save(user);
        cs.flush();
        String method = amr(provider);
        return signedIn(auth.signInWith(user, List.of(method), http));
    }

    /**
     * The account for a verified identity when an invitation is accepted with Google or Apple: the linked account, or
     * the account with that email (the invitation and the provider both vouch for the address), or a new one.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = com.pointregister.exception.ApiError.class)
    public AppUser userForInvitation(VerifiedIdentity id, String fullName) {
        UserIdentity known = findIdentity(id.provider(), id.subject());
        if (known != null) {
            AppUser user = cs.getById(AppUser.class, known.getUserId());
            requireUsable(user);
            return user;
        }
        AppUser existing = auth.findUser(id.email());
        if (existing == null) return createUser(id, fullName);
        // as with sign-in, an existing account is linked only after it is confirmed (password or emailed code)
        throw new ApiError(HttpStatus.CONFLICT, "You already have an account with this email. Accept with your password, "
                + "or sign in with " + IdTokenVerifier.display(id.provider()) + " first to link it.", "LINK_REQUIRED");
    }

    /** The account a verified identity belongs to: the linked one, else the one with its email; null for a new person. */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true, noRollbackFor = com.pointregister.exception.ApiError.class)
    public AppUser existingUser(VerifiedIdentity id) {
        UserIdentity known = findIdentity(id.provider(), id.subject());
        return known != null ? cs.getById(AppUser.class, known.getUserId()) : auth.findUser(id.email());
    }

    /** Whether this provider account is already linked to an account. */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true, noRollbackFor = com.pointregister.exception.ApiError.class)
    public boolean isLinked(VerifiedIdentity id) {
        return findIdentity(id.provider(), id.subject()) != null;
    }

    /** Verifies an ID token and checks its nonce without using it up: call {@link #useNonce} before granting anything. */
    @Transactional(propagation = Propagation.MANDATORY, readOnly = true, noRollbackFor = ApiError.class)
    public VerifiedIdentity verify(UserIdentity.Provider provider, String idToken, String nonce, String binding) {
        return verifier.verify(provider, idToken, nonce, binding);
    }

    /** Uses up the nonce of a token verified with {@link #verify}. */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void useNonce(String nonce, String binding) {
        verifier.useNonce(nonce, binding);
    }

    // ---- helpers

    private OAuthResult linkRequired(AppUser user, VerifiedIdentity id) {
        String linkId = UUID.randomUUID().toString();
        String token = jwt.issueStep(LINK_TOKEN, user.getId().toString(), Map.of(
                "provider", id.provider().name(), "psub", id.subject(), "pemail", id.email(),
                "relay", id.privateRelay(), "lid", linkId), LINK_TTL);
        List<String> methods = new ArrayList<>();
        if (user.getPasswordHash() != null) methods.add("password");
        if (sendLinkCode(user, id.provider(), linkId)) methods.add("email_code");
        return new OAuthResult(OAuthOutcome.LINK_REQUIRED, null, token, user.getEmail(), methods, null, null);
    }

    /** Emails a code bound to this link attempt; false when too many were sent lately. */
    private boolean sendLinkCode(AppUser user, UserIdentity.Provider provider, String linkId) {
        long recent = EmailToken.query(cs.getEm())
                .where(EmailToken._userId, user.getId())
                .andWhere(EmailToken._purpose, EmailToken.Purpose.LINK)
                .andWhere(EmailToken._createdAt, ">", AppTime.now().minus(LINK_CODE_WINDOW))
                .count();
        if (recent >= MAX_LINK_CODES_PER_WINDOW) return false;
        String code = JavaUtils.getOtp();
        EmailToken token = new EmailToken();
        UUID id = token.ensureId();
        token.setUserId(user.getId());
        token.setPurpose(EmailToken.Purpose.LINK);
        token.setTokenHash(JavaUtils.sha256(LINK_TOKEN + ":" + linkId));
        token.setCodeHash(JavaUtils.sha256(id + ":" + code));
        token.setExpiresAt(AppTime.now().plus(LINK_TTL));
        cs.save(token);
        mailer.sendLinkCode(user.getEmail(), user.getFullName(), IdTokenVerifier.display(provider), code);
        return true;
    }

    private void checkLinkCode(AppUser user, String linkId, String code) {
        OffsetDateTime now = AppTime.now();
        EmailToken token = linkId == null ? null : EmailToken.query(cs.getEm())
                .where(EmailToken._tokenHash, JavaUtils.sha256(LINK_TOKEN + ":" + linkId))
                .andWhere(EmailToken._purpose, EmailToken.Purpose.LINK)
                .execute();
        if (token == null || !token.getUserId().equals(user.getId()) || !token.isUsable(now)
                || token.getAttempts() >= MAX_CODE_ATTEMPTS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "This code is no longer valid. Start again.", "CODE_INVALID");
        }
        if (!JavaUtils.constantTimeEquals(token.getCodeHash(), JavaUtils.sha256(token.getId() + ":" + code))) {
            token.setAttempts(token.getAttempts() + 1);
            cs.save(token);
            throw new ApiError(HttpStatus.BAD_REQUEST, "That code is not right. Check the email and try again.", "CODE_INVALID");
        }
        token.setUsedAt(now);
        cs.save(token);
    }

    private AppUser createUser(VerifiedIdentity id, String fullName) {
        AppUser user = new AppUser();
        user.ensureId();
        user.setEmail(id.email());
        user.setFullName(JavaUtils.trimToNull(fullName) != null ? fullName.trim() : JavaUtils.trimToNull(id.name()));
        user.setEmailVerifiedAt(AppTime.now());
        cs.save(user);
        cs.save(identityFor(user, id));
        cs.flush();
        return user;
    }

    private static UserIdentity identityFor(AppUser user, VerifiedIdentity id) {
        UserIdentity identity = new UserIdentity();
        identity.setUserId(user.getId());
        identity.setProvider(id.provider());
        identity.setProviderSubject(id.subject());
        identity.setProviderEmail(id.email());
        identity.setPrivateRelay(id.privateRelay());
        return identity;
    }

    private UserIdentity findIdentity(UserIdentity.Provider provider, String subject) {
        return UserIdentity.query(cs.getEm())
                .where(UserIdentity._provider, provider)
                .andWhere(UserIdentity._providerSubject, subject)
                .execute();
    }

    private static void requireUsable(AppUser user) {
        if (user.getStatus() == AppUser.Status.DISABLED) {
            throw new ApiError(HttpStatus.FORBIDDEN, "This account is disabled.", "ACCOUNT_DISABLED");
        }
    }

    private static String amr(UserIdentity.Provider provider) {
        return provider.name().toLowerCase(Locale.ROOT);
    }

    private static OAuthResult signedIn(AuthService.SignedIn signedIn) {
        OAuthOutcome outcome = signedIn.response().isMfaChallenge() ? OAuthOutcome.MFA_REQUIRED
                : signedIn.response().isEnrolOnly() ? OAuthOutcome.MFA_ENROLMENT_REQUIRED : OAuthOutcome.SIGNED_IN;
        return new OAuthResult(outcome, signedIn.response(), null, null, null, null, signedIn.refreshToken());
    }
}
