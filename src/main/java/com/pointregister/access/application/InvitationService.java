package com.pointregister.access.application;

import com.pointregister.access.api.AccessRecords.*;
import com.pointregister.access.domain.Invitation;
import com.pointregister.access.domain.Membership;
import com.pointregister.audit.application.AuditService;
import com.pointregister.config.TenantSession;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.identity.application.AuthService;
import com.pointregister.identity.application.IdTokenVerifier.VerifiedIdentity;
import com.pointregister.identity.application.OAuthService;
import com.pointregister.identity.domain.AppUser;
import com.pointregister.notification.Mailer;
import com.pointregister.organisation.domain.Branch;
import com.pointregister.organisation.domain.Organisation;
import com.pointregister.records.PagedResult;
import com.pointregister.reference.domain.Role;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Inviting people into the organisation. The emailed link carries {@code <organisationId>.<secret>}: accepting
 * happens before the person is signed in, so the organisation in the token is bound for row-level security and the
 * invitation is then found by the SHA-256 of the whole token. A forged organisation id finds nothing.
 * <p>
 * An actor limited to some branches sees and manages only invitations limited to branches they reach. Accepting
 * checks again that the inviter may still give what the invitation grants.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = com.pointregister.exception.ApiError.class)
public class InvitationService {
    static final Duration TTL = Duration.ofDays(7);

    /** Invitations limited to branches within :paths (for an actor limited to some branches). */
    private static final String IN_SCOPE_IDS = """
            SELECT i.id FROM invitation i JOIN branch b ON b.id = i.home_branch_id
            WHERE i.organisation_id = :org AND i.branch_scope = 'SELECTED'
              AND b.path <@ ANY(CAST(:paths AS ltree[]))
              AND NOT EXISTS (SELECT 1 FROM unnest(i.branch_ids) AS x(id) JOIN branch b2 ON b2.id = x.id
                              WHERE NOT (b2.path <@ ANY(CAST(:paths AS ltree[]))))""";

    private final CrudService cs;
    private final MembershipRules rules;
    private final AccessService access;
    private final PermissionCatalog permissions;
    private final AuditService audit;
    private final Mailer mailer;
    private final AuthService auth;
    private final OAuthService oauth;
    private final MemberService members;
    private final com.pointregister.privacy.application.LegalAcceptances legal;
    private final com.pointregister.privacy.application.PrivacySettings privacy;

    public InvitationService(CrudService cs, MembershipRules rules, AccessService access, PermissionCatalog permissions,
                             AuditService audit, Mailer mailer, AuthService auth, OAuthService oauth, MemberService members,
                             com.pointregister.privacy.application.LegalAcceptances legal,
                             com.pointregister.privacy.application.PrivacySettings privacy) {
        this.legal = legal;
        this.privacy = privacy;
        this.members = members;
        this.cs = cs;
        this.rules = rules;
        this.access = access;
        this.permissions = permissions;
        this.audit = audit;
        this.mailer = mailer;
        this.auth = auth;
        this.oauth = oauth;
    }

    // ---- managing (signed in, USER_INVITE)

    public PagedResult<InvitationView> list(Pageable pageable, boolean pendingOnly) {
        Pagination<Invitation> pagination = new Pagination<>(Invitation.class, cs);
        OffsetDateTime now = AppTime.now();
        BranchScope scope = access.scope();
        List<UUID> visible = scope.all() ? null : cs.sql(IN_SCOPE_IDS)
                .param("org", CurrentUser.organisationId())
                .param("paths", scope.sqlArray())
                .list(row -> (UUID) row.get(0));
        SectorScope sectors = access.sectorScope();
        // an actor limited to some sectors sees only invitations limited to sectors they reach
        List<UUID> sectorVisible = sectors.all() ? null : cs.sql("""
                        SELECT id FROM invitation WHERE organisation_id = :org AND sector_scope = 'SELECTED'
                        AND sector_codes <@ CAST(:codes AS text[])""")
                .param("org", CurrentUser.organisationId())
                // sector codes are A-Z and _ only, so a plain array literal is safe
                .param("codes", "{" + String.join(",", sectors.codes()) + "}")
                .list(row -> (UUID) row.get(0));
        if (sectorVisible != null) {
            Set<UUID> allowed = new HashSet<>(sectorVisible);
            visible = visible == null ? sectorVisible : visible.stream().filter(allowed::contains).toList();
        }
        List<UUID> visibleIds = visible;
        PagedResult<Invitation> page = pagination.page(pageable, qb -> {
            qb.where(Invitation._organisationId, CurrentUser.organisationId());
            if (visibleIds != null) qb.andWhereIn(Invitation._id, visibleIds.isEmpty() ? List.of(new UUID(0, 0)) : visibleIds);
            if (pendingOnly) {
                qb.andWhereIsNull(Invitation._acceptedAt).andWhereIsNull(Invitation._revokedAt)
                        .andWhere(Invitation._expiresAt, ">", now);
            }
            if (!pageable.getSort().isSorted()) qb.orderByDesc(Invitation._createdAt).thenByDesc(Invitation._id);
        });
        Map<UUID, BranchRef> branches = rules.branchRefs(page.pageResult().stream()
                .flatMap(i -> allBranchIds(i).stream()).toList());
        return pagination.map(page, i -> view(i, branches, now));
    }

    @Transactional
    public InvitationView create(CreateInvitationRequest request) {
        UUID org = CurrentUser.organisationId();
        AppUser inviter = cs.getById(AppUser.class, CurrentUser.id());
        if (!inviter.isEmailVerified()) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Verify your email address before inviting people.", "EMAIL_NOT_VERIFIED");
        }
        String role = rules.checkAssignableRole(request.roleCode());
        Membership.BranchScope scope = request.branchScope() == null ? Membership.BranchScope.SELECTED : request.branchScope();
        List<UUID> extras = rules.checkBranches(request.homeBranchId(), scope, request.branchIds());
        // a manager limited to some sectors invites into those by default; the checks are a member edit's
        SectorScope actorSectors = access.sectorScope();
        Membership.SectorScope sectorScope = request.sectorScope() != null ? request.sectorScope()
                : actorSectors.all() ? Membership.SectorScope.ALL : Membership.SectorScope.SELECTED;
        List<String> requestedSectors = request.sectorScope() == null && request.sectorCodes() == null && !actorSectors.all()
                ? List.copyOf(actorSectors.codes()) : request.sectorCodes();
        List<String> sectorCodes = members.checkSectors(role, sectorScope, requestedSectors);
        String email = request.email().trim().toLowerCase(Locale.ROOT);

        AppUser existing = AppUser.query(cs.getEm()).where(AppUser._email, email).execute();
        if (existing != null) {
            Membership member = Membership.query(cs.getEm())
                    .where(Membership._organisationId, org)
                    .andWhere(Membership._userId, existing.getId())
                    .execute();
            if (member != null && member.getStatus() != Membership.Status.REMOVED) {
                throw new ApiError(HttpStatus.CONFLICT, email + " is already a member of this organisation.", "ALREADY_MEMBER");
            }
        }
        // a new invitation replaces an open one for the same email
        cs.sql("UPDATE invitation SET revoked_at = now(), updated_at = now(), version = version + 1 "
                        + "WHERE organisation_id = :org AND email = :email AND accepted_at IS NULL AND revoked_at IS NULL")
                .param("org", org)
                .param("email", email)
                .update();

        Invitation invitation = new Invitation();
        invitation.setOrganisationId(org);
        invitation.setEmail(email);
        invitation.setFullName(JavaUtils.trimToNull(request.fullName()));
        invitation.setRoleCode(role);
        invitation.setHomeBranchId(request.homeBranchId());
        invitation.setBranchScope(scope);
        invitation.setBranchIds(extras.toArray(new UUID[0]));
        invitation.setSectorScope(sectorScope);
        invitation.setSectorCodes(sectorCodes.toArray(new String[0]));
        invitation.setInvitedBy(inviter.getId());
        String token = issueToken(invitation);
        cs.save(invitation);
        cs.flush();
        send(invitation, inviter, token);
        return view(invitation, rules.branchRefs(allBranchIds(invitation)), AppTime.now());
    }

    @Transactional
    public InvitationView resend(UUID id) {
        Invitation invitation = manageable(id);
        OffsetDateTime now = AppTime.now();
        Invitation.State state = invitation.state(now);
        if (state == Invitation.State.ACCEPTED || state == Invitation.State.REVOKED) {
            throw new ApiError(HttpStatus.CONFLICT, "This invitation was already " + state.name().toLowerCase(Locale.ROOT) + ".", "INVITATION_CLOSED");
        }
        AppUser inviter = cs.getById(AppUser.class, CurrentUser.id());
        // a fresh link: the old one stops working
        String token = issueToken(invitation);
        cs.save(invitation);
        cs.flush();
        audit.record(invitation.getOrganisationId(), inviter.getId(), "INVITATION_RESENT", "invitation", invitation.getId(), null);
        send(invitation, inviter, token);
        return view(invitation, rules.branchRefs(allBranchIds(invitation)), now);
    }

    @Transactional
    public void revoke(UUID id) {
        Invitation invitation = manageable(id);
        if (invitation.getAcceptedAt() != null) {
            throw new ApiError(HttpStatus.CONFLICT, "This invitation was already accepted. Remove the member instead.", "INVITATION_CLOSED");
        }
        if (invitation.getRevokedAt() != null) return;
        invitation.setRevokedAt(AppTime.now());
        cs.save(invitation);
        cs.flush();
    }

    // ---- accepting (public, by token)

    public InvitationPreview preview(String token) {
        Opened opened = open(token, false);
        Invitation invitation = opened.invitation();
        Branch home = cs.findById(Branch.class, invitation.getHomeBranchId()).orElse(null);
        Role role = Role.query(cs.getEm()).where(Role._code, invitation.getRoleCode()).execute();
        boolean existing = auth.findUser(invitation.getEmail()) != null;
        return new InvitationPreview(opened.organisation().getName(), invitation.getEmail(), invitation.getFullName(),
                role == null ? invitation.getRoleCode() : role.getName(), home == null ? null : home.getName(),
                existing, invitation.getExpiresAt());
    }

    /**
     * Accepts the invitation and signs the person in to the organisation, with a password or a Google or Apple ID
     * token for the invited email. A new person gets an account (their email counts as verified: the link reached
     * it); someone with an account confirms it with their password or their provider.
     * <p>
     * This transaction does not roll back on {@code ApiError} (so failed password attempts are counted): every check
     * that can fail runs before anything else is written.
     */
    @Transactional(noRollbackFor = ApiError.class)
    public AuthService.SignedIn accept(AcceptInvitationRequest request, HttpServletRequest http) {
        boolean withProvider = JavaUtils.trimToNull(request.idToken()) != null;
        if (!withProvider && JavaUtils.trimToNull(request.password()) == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose a password, or continue with Google or Apple.", "CREDENTIALS_REQUIRED");
        }
        Opened opened = open(request.token(), true);
        Invitation invitation = opened.invitation();
        Organisation organisation = opened.organisation();
        Branch home = cs.findById(Branch.class, invitation.getHomeBranchId()).orElse(null);
        if (home == null || !home.isActive()) {
            throw new ApiError(HttpStatus.CONFLICT, "The branch you were invited to is closed. Ask for a new invitation.", "BRANCH_CLOSED");
        }
        checkInviterStillMayGrant(invitation);

        VerifiedIdentity identity = null;
        if (withProvider) {
            if (request.provider() == null) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Say which provider the ID token is from.", "PROVIDER_REQUIRED");
            }
            identity = oauth.verify(request.provider(), request.idToken(), request.nonce(),
                    com.pointregister.config.AuthCookies.readNonceBinding(http));
            if (!identity.email().equalsIgnoreCase(invitation.getEmail())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "This invitation is for " + invitation.getEmail()
                        + ". Sign in with that account.", "EMAIL_MISMATCH");
            }
        }

        AppUser user = identity != null ? oauth.existingUser(identity) : auth.findUser(invitation.getEmail());
        if (user != null && !user.getEmail().equalsIgnoreCase(invitation.getEmail())) {
            // a linked Google / Apple account whose address changed belongs to someone other than the invitee
            throw new ApiError(HttpStatus.BAD_REQUEST, "This invitation is for " + invitation.getEmail()
                    + ". Sign in with that account.", "EMAIL_MISMATCH");
        }
        if (identity != null && user != null && !oauth.isLinked(identity)) {
            throw new ApiError(HttpStatus.CONFLICT, "You already have an account with this email. Accept with your password, "
                    + "or sign in with that provider first to link it.", "LINK_REQUIRED");
        }
        Membership membership = null;
        java.util.Map<com.pointregister.privacy.application.LegalRules.DocType, String> accepted = null;
        if (user != null) {
            TenantSession.bind(cs.getEm(), organisation.getId(), user.getId());
            membership = Membership.query(cs.getEm())
                    .where(Membership._organisationId, organisation.getId())
                    .andWhere(Membership._userId, user.getId())
                    .execute();
            if (membership != null && membership.getStatus() != Membership.Status.REMOVED) {
                throw new ApiError(HttpStatus.CONFLICT, "You are already a member of this organisation. Sign in instead.", "ALREADY_MEMBER");
            }
            // checked before anything is written (the transaction keeps what is written on an ApiError)
            accepted = agreement(user, request);
            if (identity == null) {
                auth.confirmPassword(user, request.password());
                // the invitation reached this address: it is the person's
                auth.markEmailVerified(user);
            }
        }
        if (accepted == null) accepted = agreement(null, request);
        String fullName = request.fullName() != null ? request.fullName() : invitation.getFullName();
        if (identity != null) {
            // every check has passed: the token's nonce is used up now, so a retry after an error can send it again
            oauth.useNonce(request.nonce(), com.pointregister.config.AuthCookies.readNonceBinding(http));
            // links the identity to the existing account, or creates the account
            user = oauth.userForInvitation(identity, fullName);
        } else if (user == null) {
            user = auth.createPasswordUser(invitation.getEmail(), fullName, request.password(), true);
        }
        TenantSession.bind(cs.getEm(), organisation.getId(), user.getId());

        if (membership == null) {
            membership = new Membership();
            membership.setOrganisationId(organisation.getId());
            membership.setUserId(user.getId());
        }
        membership.setRoleCode(invitation.getRoleCode());
        membership.setStatus(Membership.Status.ACTIVE);
        membership.setHomeBranchId(home.getId());
        membership.setLastActiveBranchId(null);
        membership.setBranchScope(invitation.getBranchScope());
        membership.clearHomeReview();
        membership.setJoinedAt(AppTime.now());
        cs.save(membership);
        cs.flush();
        // extra branches closed since the invitation are still given: their subtrees may reopen
        List<UUID> extras = invitation.getBranchScope() == Membership.BranchScope.SELECTED
                ? existingBranches(Arrays.asList(invitation.getBranchIds())) : List.of();
        rules.replaceBranches(membership, extras);
        // sectors disabled since the invitation are left out; with none left the limit would shut the member out of
        // everything, so the invitation is refused instead
        List<String> sectorCodes = List.of();
        if (invitation.getSectorScope() == Membership.SectorScope.SELECTED) {
            Set<String> enabled = new HashSet<>();
            com.pointregister.catalogue.domain.OrganisationSector.query(cs.getEm())
                    .whereIsNull(com.pointregister.catalogue.domain.OrganisationSector._deletedAt)
                    .list().forEach(o -> enabled.add(o.getSectorCode()));
            sectorCodes = Arrays.stream(invitation.getSectorCodes()).filter(enabled::contains).toList();
            if (sectorCodes.isEmpty()) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "This invitation is no longer valid. Ask for a new one.", "INVITATION_INVALID");
            }
        }
        members.writeSectors(membership, invitation.getSectorScope(), sectorCodes);
        cs.save(membership);

        invitation.setAcceptedAt(AppTime.now());
        cs.save(invitation);
        cs.flush();
        legal.recordForPerson(user.getId(), organisation.getId(), accepted);
        privacy.recordAtSignup(user.getId(), Boolean.TRUE.equals(request.marketingConsent()),
                com.pointregister.privacy.domain.PrivacySetting.Source.INVITATION, organisation.getId());
        String method = identity == null ? "pwd" : identity.provider().name().toLowerCase(Locale.ROOT);
        audit.record(organisation.getId(), user.getId(), "INVITATION_ACCEPTED", "membership", membership.getId(),
                Map.of("invitationId", invitation.getId().toString(), "role", membership.getRoleCode(), "method", method));
        return auth.signInTo(user, membership, List.of(method), http);
    }

    // ---- helpers

    private record Opened(Invitation invitation, Organisation organisation) {
    }

    /**
     * Binds the token's organisation and finds its open invitation (locked when it is about to be accepted, so two
     * accepts of one link run one after the other); 400 for anything invalid, used or expired.
     */
    private Opened open(String token, boolean lock) {
        UUID organisationId = organisationOf(token);
        TenantSession.bind(cs.getEm(), organisationId, null);
        var query = Invitation.query(cs.getEm()).where(Invitation._tokenHash, JavaUtils.sha256(token.trim()));
        if (lock) query.forUpdate();
        Invitation invitation = query.execute();
        OffsetDateTime now = AppTime.now();
        if (invitation == null || invitation.state(now) == Invitation.State.REVOKED
                || invitation.state(now) == Invitation.State.ACCEPTED) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "This invitation link is no longer valid.", "INVITATION_INVALID");
        }
        if (invitation.state(now) == Invitation.State.EXPIRED) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "This invitation has expired. Ask for a new one.", "INVITATION_EXPIRED");
        }
        Organisation organisation = cs.findById(Organisation.class, organisationId).orElse(null);
        if (organisation == null || organisation.getStatus() != Organisation.Status.ACTIVE) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "This invitation link is no longer valid.", "INVITATION_INVALID");
        }
        return new Opened(invitation, organisation);
    }

    /**
     * The person who sent the invitation must still be an active member who may invite, and still reach everything
     * the invitation gives. Otherwise a demoted or removed admin's open invitations stop working.
     */
    private void checkInviterStillMayGrant(Invitation invitation) {
        Membership inviter = Membership.query(cs.getEm())
                .where(Membership._organisationId, invitation.getOrganisationId())
                .andWhere(Membership._userId, invitation.getInvitedBy())
                .execute();
        boolean allowed = inviter != null && inviter.isActive()
                && permissions.has(inviter.getRoleCode(), "USER_INVITE")
                && access.reachesAll(access.computeScope(inviter.getId()), invitation.getBranchScope(),
                invitation.getHomeBranchId(), Arrays.asList(invitation.getBranchIds()))
                && access.computeSectorScope(inviter.getId()).reachesAll(invitation.getSectorScope() == Membership.SectorScope.ALL,
                Arrays.asList(invitation.getSectorCodes()));
        if (!allowed) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "This invitation is no longer valid. Ask for a new one.", "INVITATION_INVALID");
        }
    }

    /** The invitation, if the actor may manage it: 404 for one granting access beyond the actor's branches. */
    private Invitation manageable(UUID id) {
        Invitation invitation = cs.getById(Invitation.class, id);
        if (!access.reachesAll(access.scope(), invitation.getBranchScope(), invitation.getHomeBranchId(),
                Arrays.asList(invitation.getBranchIds()))
                || !access.sectorScope().reachesAll(invitation.getSectorScope() == Membership.SectorScope.ALL,
                Arrays.asList(invitation.getSectorCodes()))) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Invitation not found with id: " + id, "NOT_FOUND");
        }
        return invitation;
    }

    static UUID organisationOf(String token) {
        if (token != null) {
            int dot = token.trim().indexOf('.');
            if (dot > 0) {
                try {
                    return UUID.fromString(token.trim().substring(0, dot));
                } catch (IllegalArgumentException ignored) {
                    // falls through
                }
            }
        }
        throw new ApiError(HttpStatus.BAD_REQUEST, "This invitation link is no longer valid.", "INVITATION_INVALID");
    }

    /** A new token for the invitation (its hash stored, expiry reset); returns the raw token for the email. */
    private static String issueToken(Invitation invitation) {
        String token = invitation.getOrganisationId() + "." + JavaUtils.generateRandomToken();
        invitation.setTokenHash(JavaUtils.sha256(token));
        invitation.setExpiresAt(AppTime.now().plus(TTL));
        return token;
    }

    private void send(Invitation invitation, AppUser inviter, String token) {
        Organisation organisation = cs.getById(Organisation.class, invitation.getOrganisationId());
        Role role = Role.query(cs.getEm()).where(Role._code, invitation.getRoleCode()).execute();
        mailer.sendInvitation(invitation.getEmail(), organisation.getName(),
                inviter.getFullName() != null ? inviter.getFullName() : inviter.getEmail(),
                role == null ? invitation.getRoleCode() : role.getName(), token);
    }

    private List<UUID> existingBranches(List<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        Set<UUID> found = new HashSet<>();
        Branch.query(cs.getEm()).whereIn(Branch._id, ids).list().forEach(b -> found.add(b.getId()));
        return ids.stream().filter(found::contains).toList();
    }

    private static List<UUID> allBranchIds(Invitation invitation) {
        List<UUID> ids = new ArrayList<>(Arrays.asList(invitation.getBranchIds()));
        ids.add(invitation.getHomeBranchId());
        return ids;
    }

    private static InvitationView view(Invitation i, Map<UUID, BranchRef> branches, OffsetDateTime now) {
        return new InvitationView(i.getId(), i.getEmail(), i.getFullName(), i.getRoleCode(),
                branches.get(i.getHomeBranchId()), i.getBranchScope().name(),
                Arrays.stream(i.getBranchIds()).map(branches::get).filter(Objects::nonNull).toList(),
                i.getSectorScope().name(), Arrays.stream(i.getSectorCodes()).sorted().toList(), i.state(now), i.getExpiresAt(), i.getCreatedAt(), i.getCreatedBy());
    }

    /**
     * The terms and privacy policy the person agrees to by joining: asked of anyone who has not accepted the current
     * versions yet (400 {@code TERMS_NOT_ACCEPTED}, 409 {@code TERMS_VERSION_STALE}). {@code user}: an existing account,
     * bound in this transaction.
     */
    private java.util.Map<com.pointregister.privacy.application.LegalRules.DocType, String> agreement(
            com.pointregister.identity.domain.AppUser user, com.pointregister.access.api.AccessRecords.AcceptInvitationRequest request) {
        boolean agreedBefore = user != null && legal.hasAccepted(user.getId(), com.pointregister.privacy.application.LegalRules.AT_JOINING);
        if (agreedBefore && (request.acceptedLegal() == null || request.acceptedLegal().isEmpty())) return java.util.Map.of();
        return legal.check(request.acceptedLegal(), com.pointregister.privacy.application.LegalRules.AT_JOINING);
    }
}
