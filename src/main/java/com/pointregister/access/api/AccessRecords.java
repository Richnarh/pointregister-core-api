package com.pointregister.access.api;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pointregister.access.domain.Invitation;
import com.pointregister.access.domain.Membership;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Requests and responses of the members and invitations endpoints. */
public final class AccessRecords {
    private AccessRecords() {
    }

    /** A branch as shown next to a member or an invitation. */
    public record BranchRef(UUID id, String name, String status) {
    }

    // ---- invitations

    /**
     * Invite someone: a role, a home branch (required) and a branch scope. With {@code SELECTED} the member reaches the
     * home branch's subtree plus the subtrees of {@code branchIds}; with {@code ALL} every branch.
     */
    public record CreateInvitationRequest(
            @NotBlank @Email @Size(max = 254) String email,
            @Size(max = 160) String fullName,
            @NotBlank String roleCode,
            UUID homeBranchId,
            Membership.BranchScope branchScope,
            @Size(max = 50) List<UUID> branchIds,
            Membership.SectorScope sectorScope,
            @Size(max = 20) List<String> sectorCodes) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record InvitationView(UUID id, String email, String fullName, String role, BranchRef homeBranch,
                                 String branchScope, List<BranchRef> branches, String sectorScope, List<String> sectorCodes,
                                 Invitation.State state, OffsetDateTime expiresAt, OffsetDateTime createdAt, String createdBy) {
    }

    /** What the invitation link shows before it is accepted. */
    public record InvitationPreview(String organisationName, String email, String fullName, String role,
                                    String homeBranchName, boolean existingAccount, OffsetDateTime expiresAt) {
    }

    /** The link's token, sent in the body (never in the URL, where it would end up in logs and Referer headers). */
    public record InvitationTokenRequest(@NotBlank @Size(max = 200) String token) {
    }

    /**
     * Accept with the link's token, either with a password or with a Google or Apple ID token whose email matches
     * the invitation. With a password, a new person sets theirs (and their name); someone who already has an account
     * confirms it with their current password.
     */
    /**
     * {@code acceptedLegal}: the terms agreed to, {@code [{type: "terms", version}]} (needed unless the person
     * accepted the current versions already); {@code marketingConsent}: the unticked product-news box.
     */
    public record AcceptInvitationRequest(@NotBlank @Size(max = 200) String token,
                                          @Size(max = 128) String password,
                                          com.pointregister.identity.domain.UserIdentity.Provider provider,
                                          @Size(max = 8192) String idToken,
                                          @Size(max = 160) String fullName,
                                          @Size(max = 128) String nonce,
                                          @Size(max = 10) java.util.List<com.pointregister.privacy.application.LegalRules.Given> acceptedLegal,
                                          Boolean marketingConsent) {
    }

    // ---- members

    /**
     * {@code needsHomeBranch}: an Admin must give the member a new home branch, because it is closed
     * ({@code homeBranchIssue} CLOSED) or a branch move took it out of their scope (MOVED_OUT_OF_SCOPE).
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record MemberView(UUID id, UUID userId, String email, String fullName, String role, String status,
                             String branchScope, BranchRef homeBranch, List<BranchRef> branches,
                             boolean needsHomeBranch, String homeBranchIssue, OffsetDateTime joinedAt, long version,
                             String sectorScope, List<String> sectorCodes, String staffNumber, String jobTitle) {
    }

    /**
     * Change any of role, status (ACTIVE or SUSPENDED), home branch, branch scope and sector scope (SELECTED with
     * {@code sectorCodes}), and the staff number and job title (shown on the asset register; blank clears them); send
     * the version read.
     */
    public record UpdateMemberRequest(String roleCode, Membership.Status status, UUID homeBranchId,
                                      Membership.BranchScope branchScope, @Size(max = 50) List<UUID> branchIds,
                                      @NotNull Long version, Membership.SectorScope sectorScope,
                                      @Size(max = 20) List<String> sectorCodes, @Size(max = 40) String staffNumber,
                                      @Size(max = 120) String jobTitle) {
        /** The request without sector changes (callers from before sector scopes). */
        public UpdateMemberRequest(String roleCode, Membership.Status status, UUID homeBranchId,
                                   Membership.BranchScope branchScope, List<UUID> branchIds, Long version) {
            this(roleCode, status, homeBranchId, branchScope, branchIds, version, null, null, null, null);
        }

        /** The request without staff details. */
        public UpdateMemberRequest(String roleCode, Membership.Status status, UUID homeBranchId, Membership.BranchScope branchScope,
                                   List<UUID> branchIds, Long version, Membership.SectorScope sectorScope, List<String> sectorCodes) {
            this(roleCode, status, homeBranchId, branchScope, branchIds, version, sectorScope, sectorCodes, null, null);
        }
    }

    public record TransferOwnershipRequest(@NotNull UUID membershipId) {
    }
}
