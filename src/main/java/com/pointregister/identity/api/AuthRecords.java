package com.pointregister.identity.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pointregister.organisation.api.BranchDTO;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.jspecify.annotations.Nullable;
import jakarta.validation.constraints.Size;

import java.util.List;
import java.util.UUID;

/** Requests and responses of the sign-up, sign-in and session endpoints. */
public final class AuthRecords {
    private AuthRecords() {
    }

    /**
     * {@code acceptedLegal}: the terms, privacy policy and data processing agreement agreed to, each {@code {type, version}}
     * as {@code GET /legal/{type}} shows it (400 {@code TERMS_NOT_ACCEPTED}, 409 {@code TERMS_VERSION_STALE});
     * {@code marketingConsent}: the separate, unticked "send me product news and tips" box.
     */
    public record SignupRequest(
            @NotBlank @Size(min = 2, max = 160) String organisationName,
            @NotBlank @Size(max = 4) String regionCode,
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Size(max = 128) String password,
            @Size(max = 160) String fullName,
            @Size(max = 10) List<com.pointregister.privacy.application.LegalRules.Given> acceptedLegal,
            Boolean marketingConsent) {
    }

    public record LoginRequest(@NotBlank @Email String email, @NotBlank String password) {
    }

    public record ForgotPasswordRequest(@NotBlank @Email @Size(max = 254) String email) {
    }

    /** The link's {@code token}, or the {@code email} and the emailed {@code code}; and the new password. */
    public record ResetPasswordRequest(@Size(max = 128) String token, @Email @Size(max = 254) String email,
                                       @Size(max = 6) String code, @NotBlank @Size(max = 128) String password) {
    }

    public record SwitchOrganisationRequest(@NotNull UUID organisationId) {
    }

    /** Either the 6-digit {@code code} or the link's {@code token}. */
    public record VerifyEmailRequest(@Size(max = 6) String code, @Size(max = 128) String token) {
    }

    /** Re-confirm who you are: the current password, or a code from the authenticator app (or a recovery code). */
    public record ReconfirmRequest(@Size(max = 128) String password, @Size(max = 20) String code) {
    }

    public record PhoneRequest(@jakarta.validation.constraints.NotBlank @Size(max = 32) String phone) {
    }

    public record WorkEmailRequest(@jakarta.validation.constraints.NotBlank @Email @Size(max = 254) String email) {
    }

    public record OneTimeCodeRequest(@jakarta.validation.constraints.NotBlank @Size(max = 10) String code) {
    }

    public record UpdateProfileRequest(@Size(min = 1, max = 160) String fullName) {
    }

    /** The sector to work in; null (or left out) for All sectors. */
    public record ActiveSectorRequest(String sectorCode) {
    }

    /** A sector the person reaches, for the sector switcher. */
    public record SectorRef(String code, String name) {
    }

    /** {@code branchId} null: All branches (everything the person reaches). */
    public record ActiveBranchRequest(@Nullable UUID branchId) {
    }

    /**
     * What sign-up, sign-in, refresh and organisation switch return; the refresh token travels in its cookie.
     * For a person with two-factor authentication the first step returns only {@code mfaRequired}, the
     * {@code challengeId} and the {@code methods} to answer it with ({@code POST /auth/mfa/verify}); no tokens yet.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AuthResponse(String accessToken, String tokenType, Long expiresIn, SessionView session,
                               Boolean mfaRequired, String challengeId, List<String> methods,
                               Boolean mfaEnrolmentRequired) {

        public static AuthResponse signedIn(String accessToken, long expiresIn, SessionView session) {
            return new AuthResponse(accessToken, "Bearer", expiresIn, session, null, null, null, null);
        }

        public static AuthResponse mfaChallenge(String challengeId, List<String> methods) {
            return new AuthResponse(null, null, null, null, true, challengeId, methods, null);
        }

        /**
         * The organisation requires two-factor authentication and the person has none: an access token that only
         * reaches {@code /me/mfa} setup, and no refresh token. Confirming the authenticator completes the sign-in.
         */
        public static AuthResponse enrolOnly(String accessToken, long expiresIn) {
            return new AuthResponse(accessToken, "Bearer", expiresIn, null, null, null, null, true);
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        public boolean isEnrolOnly() {
            return Boolean.TRUE.equals(mfaEnrolmentRequired);
        }

        @com.fasterxml.jackson.annotation.JsonIgnore
        public boolean isMfaChallenge() {
            return Boolean.TRUE.equals(mfaRequired);
        }
    }

    /** The signed-in person in their active organisation; also what {@code GET /me} returns. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    /**
     * {@code activeSector}: the sector switcher's choice, null for All sectors; {@code accessibleSectors}: the enabled
     * sectors the person reaches, in the catalogue's order. {@code allBranches}: the branch switcher is on All branches;
     * {@code activeBranch} is then left out.
     */
    public record SessionView(UserView user, OrganisationView organisation, MembershipView membership,
                              BranchDTO homeBranch, BranchDTO activeBranch, List<BranchDTO> accessibleBranches,
                              String activeSector, List<SectorRef> accessibleSectors, boolean allBranches) {
    }

    /**
     * {@code workEmail}: the verified work email of an Apple relay user (notices go there); {@code workEmailNeeded}:
     * the person signs in with a relay address and has not given one yet.
     */
    public record UserView(UUID id, String email, String fullName, boolean emailVerified, String phoneE164,
                           boolean phoneVerified, boolean mfaEnabled, String workEmail, boolean workEmailNeeded) {
    }

    public record OrganisationView(UUID id, String code, String name, String status, String verificationStatus) {
    }

    public record MembershipView(UUID id, String role, String branchScope, List<String> permissions, String sectorScope) {
    }

    /**
     * Sign in or sign up with a Google or Apple ID token. {@code organisationName} and {@code regionCode} are needed
     * only when the person is new ({@code SIGNUP_DETAILS_REQUIRED} asks for them); Apple sends the name only on the
     * first sign-in, so the app passes it as {@code fullName}.
     */
    /** {@code nonce}: the one from {@code POST /auth/oauth/nonce} that was passed to Google or Apple. */
    /** A new person also sends {@code acceptedLegal} and {@code marketingConsent}, as at sign-up. */
    public record OAuthRequest(@NotBlank @Size(max = 8192) String idToken,
                               @Size(min = 2, max = 160) String organisationName,
                               @Size(max = 4) String regionCode,
                               @Size(max = 160) String fullName,
                               @Size(max = 128) String nonce,
                               @Size(max = 10) List<com.pointregister.privacy.application.LegalRules.Given> acceptedLegal,
                               Boolean marketingConsent) {
    }

    /** Confirm linking with the current password, or the code emailed when linking was asked for. */
    public record LinkConfirmRequest(@NotBlank @Size(max = 4096) String linkToken,
                                     @Size(max = 128) String password,
                                     @Size(max = 6) String code) {
    }

    public enum OAuthOutcome { SIGNED_IN, MFA_REQUIRED, MFA_ENROLMENT_REQUIRED, LINK_REQUIRED, SIGNUP_DETAILS_REQUIRED }

    /**
     * The result of a Google or Apple sign-in: signed in ({@code auth}), or a next step. {@code LINK_REQUIRED}: an
     * account with this email exists; confirm with one of {@code methods} ({@code password}, {@code email_code}) and
     * {@code linkToken}. {@code SIGNUP_DETAILS_REQUIRED}: send the organisation name and region again.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record OAuthResult(OAuthOutcome outcome, AuthResponse auth, String linkToken, String email,
                              List<String> methods, String suggestedName,
                              @com.fasterxml.jackson.annotation.JsonIgnore String refreshToken) {
    }

    /** One row of the organisation switcher. */
    public record OrganisationChoice(UUID id, String code, String name, String role, boolean active) {
    }
}
