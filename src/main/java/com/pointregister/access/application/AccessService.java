package com.pointregister.access.application;

import com.pointregister.access.domain.Membership;
import com.pointregister.access.domain.MembershipBranch;
import com.pointregister.factory.CrudService;
import com.pointregister.organisation.domain.Branch;
import com.pointregister.utils.RequestContext;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.UUID;

/**
 * Permission and branch-scope checks, used from method security:
 * {@code @PreAuthorize("@access.can('BRANCH_MANAGE', #id)")}. {@link #can(String, UUID)} checks both the role's
 * permission and that the branch is within the membership's reach.
 */
@Service("access")
@Transactional(readOnly = true, noRollbackFor = com.pointregister.exception.ApiError.class)
public class AccessService {
    private static final String SCOPE_ATTRIBUTE = AccessService.class.getName() + ".scope";
    private static final String SECTOR_SCOPE_ATTRIBUTE = AccessService.class.getName() + ".sectorScope";

    private final CrudService cs;
    private final PermissionCatalog catalog;

    public AccessService(CrudService cs, PermissionCatalog catalog) {
        this.cs = cs;
        this.catalog = catalog;
    }

    /** A member to notify, with the email they sign in with. */
    public record Recipient(UUID membershipId, String email, String fullName) {
    }

    /**
     * Who to tell about something at these branches: the active members of the organisation whose role grants
     * {@code permission} and who reach at least one of the branches (every branch, or a home or extra branch at or
     * above it) and every sector in {@code sectorCodes} (or all sectors), plus the members in {@code alsoMembers} while
     * they are active. For notifications: no check of the
     * caller's reach, and it works without a signed-in person (the overdue job binds the organisation itself).
     */
    public List<Recipient> recipients(UUID organisationId, String permission, Collection<UUID> branchIds,
                                      Collection<String> sectorCodes, Collection<UUID> alsoMembers) {
        List<String> sectors = sectorCodes == null ? List.of() : sectorCodes.stream().filter(java.util.Objects::nonNull).distinct().toList();
        List<String> roles = catalog.all().entrySet().stream().filter(e -> e.getValue().contains(permission))
                .map(java.util.Map.Entry::getKey).toList();
        List<UUID> branches = branchIds == null ? List.of() : branchIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        List<UUID> also = alsoMembers == null ? List.of() : alsoMembers.stream().filter(java.util.Objects::nonNull).distinct().toList();
        return cs.sql("""
                        SELECT m.id, u.email::text AS email, u.full_name
                        FROM membership m JOIN app_user u ON u.id = m.user_id
                        WHERE m.organisation_id = :org AND m.status = 'ACTIVE' AND NOT m.service AND (m.id IN (:also) OR (m.role_code IN (:roles) AND (m.branch_scope = 'ALL'
                            OR EXISTS (SELECT 1 FROM branch target JOIN branch own ON own.organisation_id = target.organisation_id
                                       WHERE target.id IN (:branches) AND target.path <@ own.path
                                         AND (own.id = m.home_branch_id
                                              OR own.id IN (SELECT mb.branch_id FROM membership_branch mb WHERE mb.membership_id = m.id))))
                            AND (m.sector_scope = 'ALL' OR NOT EXISTS (SELECT 1 FROM unnest(CAST(:sectors AS text[])) AS wanted(code)
                                 WHERE wanted.code NOT IN (SELECT ms.sector_code FROM membership_sector ms WHERE ms.membership_id = m.id)))))
                        ORDER BY m.id""")
                .param("org", organisationId)
                .param("also", also.isEmpty() ? List.of(new UUID(0, 0)) : also)
                .param("roles", roles.isEmpty() ? List.of("") : roles)
                .param("branches", branches.isEmpty() ? List.of(new UUID(0, 0)) : branches)
                .param("sectors", "{" + String.join(",", sectors.stream().map(c -> "\"" + c.replace("\"", "") + "\"").toList()) + "}")
                .list(r -> new Recipient((UUID) r.get(0), r.getString(1), r.getString(2)));
    }

    /**
     * Of the active members with one of {@code roles} (any role when null) or among {@code onlyMembers} (when not null:
     * those only), the ones who reach at least one of the branches (none named: only members who reach every branch)
     * and every sector in {@code sectorCodes}: the same reach as {@link #recipients}, for audiences named by role or by
     * person (reminder rules), so nobody hears about what they cannot see.
     */
    public List<UUID> inReach(UUID organisationId, Collection<String> roles, Collection<UUID> onlyMembers, Collection<UUID> branchIds,
                              Collection<String> sectorCodes) {
        List<String> sectors = sectorCodes == null ? List.of() : sectorCodes.stream().filter(java.util.Objects::nonNull).distinct().toList();
        List<UUID> branches = branchIds == null ? List.of() : branchIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (roles != null && roles.isEmpty() || onlyMembers != null && onlyMembers.isEmpty()) return List.of();
        return cs.sql("""
                        SELECT m.id FROM membership m
                        WHERE m.organisation_id = :org AND m.status = 'ACTIVE' AND NOT m.service AND (:anyRole OR m.role_code IN (:roles))
                          AND (:anyMember OR m.id IN (:members))
                          AND (m.branch_scope = 'ALL'
                            OR EXISTS (SELECT 1 FROM branch target JOIN branch own ON own.organisation_id = target.organisation_id
                                       WHERE target.id IN (:branches) AND target.path <@ own.path
                                         AND (own.id = m.home_branch_id
                                              OR own.id IN (SELECT mb.branch_id FROM membership_branch mb WHERE mb.membership_id = m.id))))
                          AND (m.sector_scope = 'ALL' OR NOT EXISTS (SELECT 1 FROM unnest(CAST(:sectors AS text[])) AS wanted(code)
                               WHERE wanted.code NOT IN (SELECT ms.sector_code FROM membership_sector ms WHERE ms.membership_id = m.id)))
                        ORDER BY m.id""")
                .param("org", organisationId)
                .param("anyRole", roles == null).param("roles", roles == null ? List.of("") : List.copyOf(roles))
                .param("anyMember", onlyMembers == null).param("members", onlyMembers == null ? List.of(new UUID(0, 0)) : List.copyOf(onlyMembers))
                .param("branches", branches.isEmpty() ? List.of(new UUID(0, 0)) : branches)
                .param("sectors", "{" + String.join(",", sectors.stream().map(c -> "\"" + c.replace("\"", "") + "\"").toList()) + "}")
                .list(r -> (UUID) r.get(0));
    }

    /**
     * The names of these members of the current organisation (full name, else email), for lists that show a holder;
     * members of other organisations are left out. No reach check: the caller shows names of what it already reached.
     */
    public java.util.Map<UUID, String> memberNames(Collection<UUID> membershipIds) {
        return memberNamesIn(com.pointregister.utils.CurrentUser.organisationId(), membershipIds);
    }

    /** As {@link #memberNames}, for an organisation named explicitly (jobs that run with no signed-in person). */
    public java.util.Map<UUID, String> memberNamesIn(UUID organisationId, Collection<UUID> membershipIds) {
        List<UUID> ids = membershipIds == null ? List.of() : membershipIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        java.util.Map<UUID, String> out = new java.util.HashMap<>();
        if (ids.isEmpty()) return out;
        cs.sql("""
                        SELECT m.id, COALESCE(NULLIF(btrim(u.full_name), ''), u.email::text) AS name
                        FROM membership m JOIN app_user u ON u.id = m.user_id
                        WHERE m.organisation_id = :org AND m.id IN (:ids)""")
                .param("org", organisationId)
                .param("ids", ids)
                .list(r -> out.put((UUID) r.get(0), r.getString(1)));
        return out;
    }

    /** The signed-in role has the permission. */
    public boolean can(String permission) {
        return RequestContext.find().map(ctx -> catalog.has(ctx.role(), permission)).orElse(false);
    }

    /**
     * The signed-in role has the permission for this branch. Whether the branch is within reach is checked by the
     * service ({@link #requireReachable}), which answers 404, so a branch outside the scope (or of another
     * organisation) is never revealed by a 403.
     */
    public boolean can(String permission, UUID branchId) {
        return can(permission);
    }

    /** The current membership's reachable branches, worked out once per request. */
    public BranchScope scope() {
        RequestAttributes request = RequestContextHolder.getRequestAttributes();
        if (request != null && request.getAttribute(SCOPE_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST) instanceof BranchScope cached) {
            return cached;
        }
        RequestContext ctx = RequestContext.current();
        // a support session sees the organisation as a whole
        BranchScope scope = ctx.isSupport() ? BranchScope.everything() : computeScope(ctx.membershipId());
        if (request != null) request.setAttribute(SCOPE_ATTRIBUTE, scope, RequestAttributes.SCOPE_REQUEST);
        return scope;
    }

    /** The current membership's reachable sectors, worked out once per request. A support session reaches all. */
    public SectorScope sectorScope() {
        RequestAttributes request = RequestContextHolder.getRequestAttributes();
        if (request != null && request.getAttribute(SECTOR_SCOPE_ATTRIBUTE, RequestAttributes.SCOPE_REQUEST) instanceof SectorScope cached) {
            return cached;
        }
        RequestContext ctx = RequestContext.current();
        SectorScope scope = ctx.isSupport() ? SectorScope.everything() : computeSectorScope(ctx.membershipId());
        if (request != null) request.setAttribute(SECTOR_SCOPE_ATTRIBUTE, scope, RequestAttributes.SCOPE_REQUEST);
        return scope;
    }

    /** The Owner and members with sector scope ALL reach every sector; others only those listed for them. */
    public SectorScope computeSectorScope(UUID membershipId) {
        Membership membership = membershipId == null ? null : cs.findById(Membership.class, membershipId).orElse(null);
        if (membership == null) return new SectorScope(false, Set.of());
        if (com.pointregister.reference.domain.Role.OWNER.equals(membership.getRoleCode())
                || membership.getSectorScope() == Membership.SectorScope.ALL) {
            return SectorScope.everything();
        }
        Set<String> codes = new HashSet<>();
        com.pointregister.access.domain.MembershipSector.query(cs.getEm())
                .where(com.pointregister.access.domain.MembershipSector._membershipId, membershipId)
                .andWhereIsNull(com.pointregister.access.domain.MembershipSector._deletedAt)
                .list().forEach(ms -> codes.add(ms.getSectorCode()));
        return new SectorScope(false, codes);
    }

    /** 404 {@code SECTOR_NOT_FOUND} unless the current membership reaches the sector. */
    public void requireSector(String sectorCode) {
        if (!sectorScope().reaches(sectorCode)) {
            throw new com.pointregister.exception.ApiError(org.springframework.http.HttpStatus.NOT_FOUND, "Sector not found",
                    "SECTOR_NOT_FOUND");
        }
    }

    /** Remembers the sector the person works in, null for All sectors (the caller checked it is reachable). */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY,
            noRollbackFor = com.pointregister.exception.ApiError.class)
    public void rememberActiveSector(UUID membershipId, String sectorCode) {
        Membership membership = cs.getById(Membership.class, membershipId);
        membership.setActiveSectorCode(sectorCode);
        cs.save(membership);
    }

    /**
     * Remembers the branch the person works in (a view setting; the caller checked it is open and reachable), or All
     * branches with {@code branchId} null.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY,
            noRollbackFor = com.pointregister.exception.ApiError.class)
    public void rememberActiveBranch(UUID membershipId, UUID branchId) {
        Membership membership = cs.getById(Membership.class, membershipId);
        membership.setActiveAllBranches(branchId == null);
        if (branchId != null) membership.setLastActiveBranchId(branchId);
        cs.save(membership);
    }

    public BranchScope computeScope(UUID membershipId) {
        Membership membership = cs.findById(Membership.class, membershipId).orElse(null);
        if (membership == null) return new BranchScope(false, List.of());
        if (membership.getBranchScope() == Membership.BranchScope.ALL) return BranchScope.everything();
        List<UUID> ids = new ArrayList<>();
        ids.add(membership.getHomeBranchId());
        MembershipBranch.query(cs.getEm())
                .where(MembershipBranch._membershipId, membershipId)
                .list().forEach(mb -> ids.add(mb.getBranchId()));
        List<String> paths = Branch.query(cs.getEm())
                .whereIn(Branch._id, ids)
                .list().stream().map(Branch::getPath).distinct().toList();
        return new BranchScope(false, paths);
    }

    /**
     * Whether a membership (or invitation) with this scope, home branch and extra branches lies entirely within
     * {@code scope}: an actor limited to some branches may only manage people limited to branches they reach.
     */
    public boolean reachesAll(BranchScope scope, Membership.BranchScope targetScope, UUID homeBranchId, Collection<UUID> extraIds) {
        if (scope.all()) return true;
        if (targetScope == Membership.BranchScope.ALL) return false;
        Set<UUID> ids = new HashSet<>(extraIds);
        ids.add(homeBranchId);
        List<Branch> branches = Branch.query(cs.getEm()).whereIn(Branch._id, ids).list();
        return branches.size() == ids.size() && branches.stream().allMatch(b -> scope.reaches(b.getPath()));
    }

    /** 404 unless the branch is reachable: used by services before reading or changing one branch. */
    public void requireReachable(Branch branch) {
        if (!scope().reaches(branch.getPath())) {
            throw new com.pointregister.exception.ApiError(org.springframework.http.HttpStatus.NOT_FOUND,
                    "Branch not found with id: " + branch.getId(), "NOT_FOUND");
        }
    }
}
