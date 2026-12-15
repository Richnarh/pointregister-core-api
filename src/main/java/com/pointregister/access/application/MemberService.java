package com.pointregister.access.application;

import com.pointregister.access.api.AccessRecords.*;
import com.pointregister.access.domain.Membership;
import com.pointregister.access.domain.MembershipSector;
import com.pointregister.audit.application.AuditService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.factory.QueryBuilder;
import com.pointregister.factory.Row;
import com.pointregister.records.PagedResult;
import com.pointregister.reference.domain.Role;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import com.pointregister.utils.RequestContext;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * The organisation's members: role, status, home branch and branch scope. An organisation always keeps one active
 * Owner: Owner is handed over only by {@link #transferOwnership}, and only an Owner can change or remove an Owner.
 * Nobody changes their own role, status or scope.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = com.pointregister.exception.ApiError.class)
public class MemberService {
    private static final String MEMBER_SELECT = """
            SELECT m.id, m.user_id, u.email::text AS email, u.full_name, m.role_code, m.status, m.branch_scope, m.sector_scope,
                   m.home_branch_id, b.name AS home_name, b.status AS home_status, m.home_review, m.joined_at, m.version,
                   m.staff_number, m.job_title
            FROM membership m
            JOIN app_user u ON u.id = m.user_id
            JOIN branch b ON b.id = m.home_branch_id
            WHERE m.organisation_id = :org AND NOT m.service""";

    /** The organisation's active members by lower-case email (for imports that name a custodian). */
    public Map<String, UUID> activeByEmail() {
        Map<String, UUID> out = new HashMap<>();
        cs.sql("""
                        SELECT m.id, lower(u.email::text) FROM membership m JOIN app_user u ON u.id = m.user_id
                        WHERE m.organisation_id = :org AND m.status = 'ACTIVE' AND NOT m.service """)
                .param("org", CurrentUser.organisationId())
                .list(r -> new Object[]{r.get(0), r.get(1)})
                .forEach(r -> out.put((String) r[1], (UUID) r[0]));
        return out;
    }

    /** For an actor limited to some branches: only members limited to branches the actor reaches. */
    static final String IN_SCOPE = """
             AND m.branch_scope = 'SELECTED' AND b.path <@ ANY(CAST(:paths AS ltree[]))
             AND NOT EXISTS (SELECT 1 FROM membership_branch mb JOIN branch b2 ON b2.id = mb.branch_id
                             WHERE mb.membership_id = m.id AND NOT (b2.path <@ ANY(CAST(:paths AS ltree[]))))""";

    private final CrudService cs;
    private final MembershipRules rules;
    private final AuditService audit;
    private final AccessService access;

    public MemberService(CrudService cs, MembershipRules rules, AuditService audit, AccessService access) {
        this.cs = cs;
        this.rules = rules;
        this.audit = audit;
        this.access = access;
    }

    /** The Owner of a new organisation (at sign-up): every branch, at home in the Head office. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public Membership createOwner(UUID organisationId, UUID userId, UUID homeBranchId) {
        Membership owner = new Membership();
        owner.setOrganisationId(organisationId);
        owner.setUserId(userId);
        owner.setRoleCode(Role.OWNER);
        owner.setHomeBranchId(homeBranchId);
        owner.setBranchScope(Membership.BranchScope.ALL);
        owner.setJoinedAt(com.pointregister.utils.AppTime.now());
        cs.save(owner);
        return owner;
    }

    /**
     * An active member added directly, with no invitation, for the demo data ({@code demo} profile) only. No actor
     * checks: the caller is trusted. {@code branchIds} are the extra branches of a SELECTED branch scope;
     * {@code sectorCodes} limit the member when not empty.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public Membership addForDemo(UUID organisationId, UUID userId, String roleCode, UUID homeBranchId,
                                 Membership.BranchScope branchScope, List<UUID> branchIds, List<String> sectorCodes) {
        Membership m = new Membership();
        m.setOrganisationId(organisationId);
        m.setUserId(userId);
        m.setRoleCode(roleCode);
        m.setHomeBranchId(homeBranchId);
        m.setBranchScope(branchScope);
        m.setJoinedAt(com.pointregister.utils.AppTime.now());
        cs.save(m);
        cs.flush();
        rules.replaceBranches(m, branchScope == Membership.BranchScope.SELECTED && branchIds != null ? branchIds : List.of());
        boolean limited = sectorCodes != null && !sectorCodes.isEmpty();
        writeSectors(m, limited ? Membership.SectorScope.SELECTED : Membership.SectorScope.ALL, limited ? sectorCodes : List.of());
        cs.save(m);
        cs.flush();
        return m;
    }

    /** A member to pick (a custodian, a minister, a trustee): no role, scope or contact details beyond the email. */
    public record MemberPick(UUID membershipId, String name, String email, UUID homeBranchId, String homeBranchName) {
    }

    /**
     * {@code GET /members/pick?q=}: the organisation's active members by name or email, at most 50, for the pickers of
     * those who assign custody, appoint people, give an HSE action an owner or reassign a leaver's assets, without managing users.
     */
    public List<MemberPick> pick(String q) {
        String like = q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        Map<String, Object> p = new HashMap<>();
        p.put("org", CurrentUser.organisationId());
        String where = "";
        if (like != null) {
            where = " AND (lower(COALESCE(u.full_name, '')) LIKE :q OR lower(u.email::text) LIKE :q)";
            p.put("q", like);
        }
        return cs.sql("""
                        SELECT m.id AS id, COALESCE(NULLIF(btrim(u.full_name), ''), u.email::text) AS name, u.email::text AS email,
                               m.home_branch_id AS home, b.name AS home_name
                        FROM membership m JOIN app_user u ON u.id = m.user_id LEFT JOIN branch b ON b.id = m.home_branch_id
                        WHERE m.organisation_id = :org AND m.status = 'ACTIVE' AND m.deleted_at IS NULL AND NOT m.service""" + where + " ORDER BY 2 LIMIT 50")
                .params(p)
                .list(r -> new MemberPick((UUID) r.get(0), r.getString(1), r.getString(2), (UUID) r.get(3), r.getString(4)));
    }

    /**
     * Members by name, filtered by name or email, status and role; removed members only when asked for.
     * {@code needsHomeBranch}: only those whose home branch is closed or was moved out of their scope.
     */
    public PagedResult<MemberView> list(Pageable pageable, String search, Membership.Status status, String role,
                                        boolean needsHomeBranch) {
        StringBuilder sql = new StringBuilder(MEMBER_SELECT);
        Map<String, Object> params = new HashMap<>();
        params.put("org", CurrentUser.organisationId());
        if (status != null) {
            sql.append(" AND m.status = :status");
            params.put("status", status.name());
        } else {
            sql.append(" AND m.status <> 'REMOVED'");
        }
        BranchScope scope = access.scope();
        if (!scope.all()) {
            sql.append(" ").append(IN_SCOPE);
            params.put("paths", scope.sqlArray());
        }
        if (needsHomeBranch) {
            sql.append(" AND (b.status = 'CLOSED' OR (m.home_review IS NOT NULL AND m.branch_scope = 'SELECTED'))");
        }
        if (role != null && !role.isBlank()) {
            sql.append(" AND m.role_code = :role");
            params.put("role", role.trim().toUpperCase(Locale.ROOT));
        }
        String q = JavaUtils.trimToNull(search);
        if (q != null) {
            sql.append(" AND (lower(coalesce(u.full_name, '')) LIKE :q OR lower(u.email::text) LIKE :q)");
            params.put("q", "%" + q.toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        sql.append(" ORDER BY lower(coalesce(u.full_name, u.email::text)), m.id");
        QueryBuilder<Row> query = cs.sql(sql.toString()).params(params);
        PagedResult<Row> page = Pagination.nativePage(query, pageable, row -> row);
        Map<UUID, List<UUID>> extras = extrasOf(page.pageResult().stream().map(r -> (UUID) r.get("id")).toList());
        Map<UUID, BranchRef> refs = rules.branchRefs(extras.values().stream().flatMap(List::stream).toList());
        Map<UUID, List<String>> sectors = sectorsOf(page.pageResult().stream().map(r -> (UUID) r.get("id")).toList());
        List<MemberView> views = page.pageResult().stream().map(r -> view(r, extras, refs, sectors)).toList();
        return new PagedResult<>(views, page.page(), page.pageSize(), page.count(), page.totalPages());
    }

    public MemberView get(UUID membershipId) {
        requireInScope(person(membershipId));
        Row row = cs.sql(MEMBER_SELECT + " AND m.id = :id")
                .param("org", CurrentUser.organisationId())
                .param("id", membershipId)
                .rows().stream().findFirst()
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Member not found with id: " + membershipId, "NOT_FOUND"));
        Map<UUID, List<UUID>> extras = extrasOf(List.of(membershipId));
        return view(row, extras, rules.branchRefs(extras.getOrDefault(membershipId, List.of())), sectorsOf(List.of(membershipId)));
    }

    @Transactional
    public MemberView update(UUID membershipId, UpdateMemberRequest request) {
        Membership member = person(membershipId);
        if (member.getStatus() == Membership.Status.REMOVED) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Member not found with id: " + membershipId, "NOT_FOUND");
        }
        // scope before version: a member out of reach must answer 404, never reveal itself with a 409
        checkMayManage(member);
        if (RequestContext.current().isSupport() && (request.roleCode() != null || request.status() != null)) {
            // support never changes who may do what in the organisation
            throw new ApiError(HttpStatus.FORBIDDEN, "Roles and access are not changed in a support session.", "NOT_IN_SUPPORT_SESSION");
        }
        if (request.version() != member.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This member was changed by someone else. Reload and try again.", "VERSION_CONFLICT");
        }
        boolean self = member.getId().equals(CurrentUser.membershipId());

        if (request.roleCode() != null && !request.roleCode().equalsIgnoreCase(member.getRoleCode())) {
            if (self) throw cannotChangeSelf();
            if (Role.OWNER.equals(member.getRoleCode())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Hand ownership to another member first.", "USE_OWNERSHIP_TRANSFER");
            }
            String role = rules.checkAssignableRole(request.roleCode());
            member.setRoleCode(role);
        }
        if (request.status() != null && request.status() != member.getStatus()) {
            if (self) throw cannotChangeSelf();
            if (request.status() != Membership.Status.ACTIVE && request.status() != Membership.Status.SUSPENDED) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "A member is either active or suspended; remove them to take them out.", "STATUS_INVALID");
            }
            if (Role.OWNER.equals(member.getRoleCode())) {
                throw new ApiError(HttpStatus.CONFLICT, "The Owner cannot be suspended.", "LAST_OWNER");
            }
            member.setStatus(request.status());
        }

        boolean scopeChange = request.branchScope() != null || request.branchIds() != null;
        if (scopeChange && self) throw cannotChangeSelf();
        if (scopeChange || request.homeBranchId() != null) {
            UUID home = request.homeBranchId() != null ? request.homeBranchId() : member.getHomeBranchId();
            Membership.BranchScope scope = request.branchScope() != null ? request.branchScope() : member.getBranchScope();
            List<UUID> wanted = request.branchIds() != null ? request.branchIds() : rules.extraBranchIds(member.getId());
            List<UUID> extras = rules.checkBranches(home, scope, wanted);
            if (!home.equals(member.getHomeBranchId())) {
                member.setHomeBranchId(home);
            }
            member.setBranchScope(scope);
            rules.replaceBranches(member, extras);
            // the Admin has looked at this member's branches: a flag from a branch move is settled (never by themselves)
            if (!self) member.clearHomeReview();
        }

        if (request.sectorScope() != null || request.sectorCodes() != null) {
            if (self) throw cannotChangeSelf();
            setSectors(member, request.sectorScope() != null ? request.sectorScope() : member.getSectorScope(),
                    request.sectorCodes() != null ? request.sectorCodes()
                            : sectorsOf(List.of(member.getId())).getOrDefault(member.getId(), List.of()));
        }

        // the person's staff details, for the asset register (CAGD): a blank clears them
        if (request.staffNumber() != null) member.setStaffNumber(request.staffNumber().isBlank() ? null : request.staffNumber().strip());
        if (request.jobTitle() != null) member.setJobTitle(request.jobTitle().isBlank() ? null : request.jobTitle().strip());

        cs.save(member);
        cs.flush();
        if (member.getStatus() == Membership.Status.SUSPENDED) endSessions(member);
        return get(member.getId());
    }

    /** Takes a member out of the organisation and ends their sessions in it. They can be invited again later. */
    @Transactional
    public void remove(UUID membershipId) {
        Membership member = person(membershipId);
        if (member.getStatus() == Membership.Status.REMOVED) return;
        if (member.getId().equals(CurrentUser.membershipId())) throw cannotChangeSelf();
        checkMayManage(member);
        if (RequestContext.current().isSupport()) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Members are not removed in a support session.", "NOT_IN_SUPPORT_SESSION");
        }
        if (Role.OWNER.equals(member.getRoleCode())) {
            throw new ApiError(HttpStatus.CONFLICT, "The Owner cannot be removed. Hand ownership over first.", "LAST_OWNER");
        }
        member.setStatus(Membership.Status.REMOVED);
        cs.save(member);
        cs.flush();
        endSessions(member);
    }

    /**
     * An erased account leaves the organisation bound in this transaction (the system context): its membership is
     * removed. An owner never gets here (ownership is handed over first).
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void removeForErasedAccount(UUID organisationId, UUID userId) {
        Membership m = Membership.query(cs.getEm()).where(Membership._organisationId, organisationId)
                .andWhere(Membership._userId, userId).execute();
        if (m == null) return;
        // the staff details identify the person: they go with the account
        m.setStaffNumber(null);
        m.setJobTitle(null);
        m.setStatus(Membership.Status.REMOVED);
        cs.save(m);
        cs.flush();
    }

    /**
     * Hands ownership to another active member: they become Owner and the current Owner becomes Admin. Needs a sign-in
     * within the last 10 minutes.
     */
    @Transactional
    public MemberView transferOwnership(UUID targetMembershipId) {
        RequestContext ctx = RequestContext.requireRecentAuth();
        Membership current = cs.getById(Membership.class, ctx.membershipId());
        if (!Role.OWNER.equals(current.getRoleCode())) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Only the Owner can hand over ownership.", "FORBIDDEN");
        }
        Membership target = person(targetMembershipId);
        if (target.getId().equals(current.getId())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose another member.", "CANNOT_CHANGE_SELF");
        }
        if (!target.isActive()) {
            throw new ApiError(HttpStatus.CONFLICT, "Ownership can only go to an active member.", "MEMBER_NOT_ACTIVE");
        }
        String previous = target.getRoleCode();
        target.setRoleCode(Role.OWNER);
        target.setBranchScope(Membership.BranchScope.ALL);
        target.clearHomeReview();
        rules.replaceBranches(target, List.of());
        current.setRoleCode(Role.ADMIN);
        cs.save(target);
        cs.save(current);
        cs.flush();
        audit.record(current.getOrganisationId(), ctx.userId(), "OWNERSHIP_TRANSFERRED", "membership", target.getId(),
                Map.of("from", current.getId().toString(), "to", target.getId().toString(), "previousRole", previous));
        return get(target.getId());
    }

    // ---- API keys' service members (managed only by ApiKeyService)

    /**
     * A new API key's service member: the user is the key's service user; role, branches and sectors are checked as
     * for an invitation (never Owner; only branches and sectors the actor reaches).
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public Membership createService(UUID userId, String roleCode, UUID homeBranchId, Membership.BranchScope branchScope,
                                    List<UUID> branchIds, Membership.SectorScope sectorScope, List<String> sectorCodes) {
        String role = rules.checkAssignableRole(roleCode);
        Membership.BranchScope scope = branchScope == null ? Membership.BranchScope.ALL : branchScope;
        List<UUID> extras = rules.checkBranches(homeBranchId, scope, branchIds == null ? List.of() : branchIds);
        Membership.SectorScope sectors = sectorScope == null ? Membership.SectorScope.ALL : sectorScope;
        List<String> codes = checkSectors(role, sectors, sectorCodes == null ? List.of() : sectorCodes);
        Membership m = new Membership();
        m.setUserId(userId);
        m.setRoleCode(role);
        m.setHomeBranchId(homeBranchId);
        m.setBranchScope(scope);
        m.setService(true);
        m.setJoinedAt(com.pointregister.utils.AppTime.now());
        cs.save(m);
        cs.flush();
        rules.replaceBranches(m, extras);
        writeSectors(m, sectors, codes);
        cs.save(m);
        cs.flush();
        return m;
    }

    /** What a key's service member reaches, for the key's view. */
    public record ServiceReach(String roleCode, UUID homeBranchId, Membership.BranchScope branchScope, List<UUID> branchIds,
                               Membership.SectorScope sectorScope, List<String> sectorCodes, Membership.Status status) {
    }

    public Map<UUID, ServiceReach> serviceReach(Collection<UUID> membershipIds) {
        Map<UUID, ServiceReach> out = new HashMap<>();
        if (membershipIds.isEmpty()) return out;
        Map<UUID, List<UUID>> extras = extrasOf(membershipIds);
        Map<UUID, List<String>> sectors = sectorsOf(membershipIds);
        Membership.query(cs.getEm()).whereIn(Membership._id, membershipIds).list().forEach(m -> out.put(m.getId(),
                new ServiceReach(m.getRoleCode(), m.getHomeBranchId(), m.getBranchScope(), extras.getOrDefault(m.getId(), List.of()),
                        m.getSectorScope(), sectors.getOrDefault(m.getId(), List.of()), m.getStatus())));
        return out;
    }

    /** The service members (of every status) the actor reaches: their branches and sectors within the actor's. */
    public List<UUID> serviceMembersInScope() {
        List<Membership> all = Membership.query(cs.getEm()).where(Membership._service, true).list();
        List<UUID> ids = all.stream().map(Membership::getId).toList();
        Map<UUID, List<UUID>> extras = extrasOf(ids);
        Map<UUID, List<String>> sectors = sectorsOf(ids);
        BranchScope scope = access.scope();
        SectorScope sectorScope = access.sectorScope();
        return all.stream()
                .filter(m -> access.reachesAll(scope, m.getBranchScope(), m.getHomeBranchId(), extras.getOrDefault(m.getId(), List.of())))
                .filter(m -> sectorScope.reachesAll(m.getSectorScope() == Membership.SectorScope.ALL, sectors.getOrDefault(m.getId(), List.of())))
                .map(Membership::getId).toList();
    }

    /** 404 unless the actor reaches everything the service member reaches (as for a member). */
    public void requireServiceInScope(UUID membershipId) {
        Membership m = cs.getById(Membership.class, membershipId);
        requireInScope(m);
        if (!access.sectorScope().reachesAll(m.getSectorScope() == Membership.SectorScope.ALL,
                sectorsOf(List.of(membershipId)).getOrDefault(membershipId, List.of()))) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Not found with id: " + membershipId, "NOT_FOUND");
        }
    }

    /** Changes a key's service member: any of role, branches, sectors (null keeps it); checked as {@link #update}. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void updateService(UUID membershipId, String roleCode, UUID homeBranchId, Membership.BranchScope branchScope,
                              List<UUID> branchIds, Membership.SectorScope sectorScope, List<String> sectorCodes) {
        Membership m = cs.getById(Membership.class, membershipId);
        if (!m.isService()) throw new ApiError(HttpStatus.NOT_FOUND, "Not found with id: " + membershipId, "NOT_FOUND");
        // every check first, then the changes: an ApiError keeps the transaction, so nothing may be half applied
        String role = roleCode != null && !roleCode.equalsIgnoreCase(m.getRoleCode()) ? rules.checkAssignableRole(roleCode) : m.getRoleCode();
        boolean branches = homeBranchId != null || branchScope != null || branchIds != null;
        UUID home = homeBranchId != null ? homeBranchId : m.getHomeBranchId();
        Membership.BranchScope scope = branchScope != null ? branchScope : m.getBranchScope();
        List<UUID> extras = branches ? rules.checkBranches(home, scope, branchIds != null ? branchIds : rules.extraBranchIds(m.getId())) : null;
        boolean sectors = sectorScope != null || sectorCodes != null;
        Membership.SectorScope sScope = sectorScope != null ? sectorScope : m.getSectorScope();
        List<String> codes = sectors ? checkSectors(role, sScope,
                sectorCodes != null ? sectorCodes : sectorsOf(List.of(m.getId())).getOrDefault(m.getId(), List.of())) : null;
        m.setRoleCode(role);
        if (branches) {
            m.setHomeBranchId(home);
            m.setBranchScope(scope);
            rules.replaceBranches(m, extras);
            m.clearHomeReview();
        }
        if (sectors) writeSectors(m, sScope, codes);
        cs.save(m);
        cs.flush();
    }

    /** Takes a key's service member out (the key was revoked): its next request is refused. */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void removeService(UUID membershipId) {
        Membership m = cs.getById(Membership.class, membershipId);
        if (!m.isService()) throw new ApiError(HttpStatus.NOT_FOUND, "Not found with id: " + membershipId, "NOT_FOUND");
        m.setStatus(Membership.Status.REMOVED);
        cs.save(m);
        cs.flush();
    }

    // ---- helpers

    /** A person's membership: an API key's service member answers 404 here (keys are managed under /api-keys). */
    private Membership person(UUID membershipId) {
        Membership m = cs.getById(Membership.class, membershipId);
        if (m.isService()) throw new ApiError(HttpStatus.NOT_FOUND, "Member not found with id: " + membershipId, "NOT_FOUND");
        return m;
    }

    /** Only an Owner may change an Owner's membership, and only members within the actor's branches. */
    private void checkMayManage(Membership member) {
        requireInScope(member);
        if (Role.OWNER.equals(member.getRoleCode()) && !Role.OWNER.equals(CurrentUser.role())) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Only the Owner can change the Owner's membership.", "FORBIDDEN");
        }
    }

    /** 404 for a member the actor cannot see: one with access beyond the actor's branches. */
    private void requireInScope(Membership member) {
        if (!access.reachesAll(access.scope(), member.getBranchScope(), member.getHomeBranchId(),
                rules.extraBranchIds(member.getId()))) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Member not found with id: " + member.getId(), "NOT_FOUND");
        }
    }

    /** Revokes the member's refresh tokens for this organisation; their access token stops at the next request. */
    private void endSessions(Membership member) {
        cs.sql("UPDATE refresh_token SET revoked_at = now(), updated_at = now(), version = version + 1 "
                        + "WHERE user_id = :user AND organisation_id = :org AND revoked_at IS NULL")
                .param("user", member.getUserId())
                .param("org", member.getOrganisationId())
                .update();
    }

    private Map<UUID, List<UUID>> extrasOf(Collection<UUID> membershipIds) {
        if (membershipIds.isEmpty()) return Map.of();
        Map<UUID, List<UUID>> map = new HashMap<>();
        com.pointregister.access.domain.MembershipBranch.query(cs.getEm())
                .whereIn(com.pointregister.access.domain.MembershipBranch._membershipId, membershipIds)
                .list().forEach(mb -> map.computeIfAbsent(mb.getMembershipId(), k -> new ArrayList<>()).add(mb.getBranchId()));
        return map;
    }

    /**
     * Limits a member to some sectors, or lifts the limit. The Owner always reaches every sector (400
     * {@code OWNER_ALL_SECTORS}); SELECTED needs at least one of the organisation's sectors (400 {@code SECTORS_REQUIRED},
     * {@code SECTOR_NOT_ENABLED}); a manager limited to some sectors grants only those, never ALL (400
     * {@code SECTOR_OUT_OF_SCOPE}).
     */
    private void setSectors(Membership member, Membership.SectorScope scope, List<String> requested) {
        writeSectors(member, scope, checkSectors(member.getRoleCode(), scope, requested));
    }

    /** The sector codes a grant of {@code scope} may give, checked as {@link #setSectors} says; empty for ALL. */
    List<String> checkSectors(String roleCode, Membership.SectorScope scope, List<String> requested) {
        SectorScope actor = access.sectorScope();
        if (Role.OWNER.equals(roleCode) && scope != Membership.SectorScope.ALL) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The Owner always reaches every sector.", "OWNER_ALL_SECTORS");
        }
        List<String> codes = MembershipRules.sectorCodes(requested);
        if (scope == Membership.SectorScope.ALL) {
            if (!actor.all()) throw outOfScope();
            codes = List.of();
        } else {
            if (codes.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose at least one sector.", "SECTORS_REQUIRED");
            Set<String> enabled = new HashSet<>();
            com.pointregister.catalogue.domain.OrganisationSector.query(cs.getEm())
                    .whereIsNull(com.pointregister.catalogue.domain.OrganisationSector._deletedAt)
                    .list().forEach(o -> enabled.add(o.getSectorCode()));
            for (String c : codes) {
                if (!enabled.contains(c)) {
                    throw new ApiError(HttpStatus.BAD_REQUEST, "This sector is not enabled: " + c, "SECTOR_NOT_ENABLED");
                }
                if (!actor.reaches(c)) throw outOfScope();
            }
        }
        return codes;
    }

    /** Sets a member's sectors as given (already checked); used by member edits and by accepting an invitation. */
    void writeSectors(Membership member, Membership.SectorScope scope, List<String> codes) {
        member.setSectorScope(scope);
        for (MembershipSector old : MembershipSector.query(cs.getEm()).where(MembershipSector._membershipId, member.getId()).list()) {
            cs.delete(old);
        }
        cs.flush();
        for (String c : codes) {
            MembershipSector ms = new MembershipSector();
            ms.setId(JavaUtils.genId());
            ms.setOrganisationId(member.getOrganisationId());
            ms.setMembershipId(member.getId());
            ms.setSectorCode(c);
            cs.save(ms);
        }
        // a sector the switcher pointed at may be out of reach now: back to All sectors
        if (member.getActiveSectorCode() != null && scope == Membership.SectorScope.SELECTED
                && !codes.contains(member.getActiveSectorCode())) {
            member.setActiveSectorCode(null);
        }
    }

    private static ApiError outOfScope() {
        return new ApiError(HttpStatus.BAD_REQUEST, "You can grant only the sectors you reach.", "SECTOR_OUT_OF_SCOPE");
    }

    /** The sectors of members limited to some sectors, by membership. */
    private Map<UUID, List<String>> sectorsOf(Collection<UUID> membershipIds) {
        Map<UUID, List<String>> out = new HashMap<>();
        if (membershipIds.isEmpty()) return out;
        MembershipSector.query(cs.getEm()).whereIn(MembershipSector._membershipId, membershipIds)
                .andWhereIsNull(MembershipSector._deletedAt).orderByAsc(MembershipSector._sectorCode).list()
                .forEach(ms -> out.computeIfAbsent(ms.getMembershipId(), k -> new ArrayList<>()).add(ms.getSectorCode()));
        return out;
    }

    private static MemberView view(Row r, Map<UUID, List<UUID>> extras, Map<UUID, BranchRef> refs, Map<UUID, List<String>> sectors) {
        UUID id = (UUID) r.get("id");
        String homeStatus = r.getString("home_status");
        // a move's flag only matters while the member is limited to some branches
        String issue = "CLOSED".equals(homeStatus) ? "CLOSED"
                : "SELECTED".equals(r.getString("branch_scope")) ? r.getString("home_review") : null;
        return new MemberView(id, (UUID) r.get("user_id"), r.getString("email"), r.getString("full_name"),
                r.getString("role_code"), r.getString("status"), r.getString("branch_scope"),
                new BranchRef((UUID) r.get("home_branch_id"), r.getString("home_name"), homeStatus),
                extras.getOrDefault(id, List.of()).stream().map(refs::get).filter(Objects::nonNull).toList(),
                issue != null, issue, r.getOffsetDateTime("joined_at"), r.longValue("version"), r.getString("sector_scope"),
                List.copyOf(sectors.getOrDefault(id, List.of())), r.getString("staff_number"), r.getString("job_title"));
    }

    private static ApiError cannotChangeSelf() {
        return new ApiError(HttpStatus.BAD_REQUEST, "You can't change your own role, status or branch access.", "CANNOT_CHANGE_SELF");
    }
}
