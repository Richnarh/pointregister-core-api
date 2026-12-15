package com.pointregister.approval.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.PermissionCatalog;
import com.pointregister.approval.domain.Approval;
import com.pointregister.approval.domain.ApprovalRule;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import com.pointregister.utils.RequestContext;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Approval rules and the approvals of movements and exits.
 * <ul>
 *   <li>The workflow calls {@link #open} when a request is made: one PENDING step per level that applies (see
 *       {@link ApprovalRules#steps}). With no rule applying the request is approved at once.</li>
 *   <li>{@link #decide} takes the lowest pending level. A rejection ends the request; the later steps are CANCELLED.</li>
 *   <li>Whether the caller may approve the subject at all is the workflow's permission ({@code MOVEMENT_APPROVE},
 *       {@code EXIT_APPROVE}) and branch reach; this service adds the step's approver role and "never your own
 *       request".</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class ApprovalService {
    /** The kinds a rule may name, per subject: the movement types and the exit types. */
    public static final Map<ApprovalRule.Subject, Set<String>> KINDS = Map.of(
            ApprovalRule.Subject.MOVEMENT, Set.of("WITHIN_BRANCH", "BRANCH_TO_BRANCH", "THIRD_PARTY", "DISPOSAL"),
            ApprovalRule.Subject.EXIT, Set.of("SOLD", "DONATED", "SCRAPPED", "DESTROYED", "LOST", "STOLEN", "RETURNED_TO_LESSOR"),
            ApprovalRule.Subject.WORK_ORDER, Set.of("PREVENTIVE", "CORRECTIVE", "INSPECTION", "CALIBRATION"),
            ApprovalRule.Subject.DISPOSAL, Set.of("SALE", "AUCTION", "TENDER", "SCRAP", "DONATION", "TRADE_IN", "WRITE_OFF", "DESTROYED"));
    /** The permission a role needs to approve each subject. */
    public static final Map<ApprovalRule.Subject, String> APPROVE_PERMISSION = Map.of(
            ApprovalRule.Subject.MOVEMENT, "MOVEMENT_APPROVE", ApprovalRule.Subject.EXIT, "EXIT_APPROVE",
            ApprovalRule.Subject.WORK_ORDER, "WORK_ORDER_APPROVE", ApprovalRule.Subject.DISPOSAL, "DISPOSAL_APPROVE");

    private final CrudService cs;
    private final AccessService access;
    private final PermissionCatalog catalog;
    private final com.pointregister.organisation.application.BranchService branches;
    private final Map<ApprovalRule.Subject, ApprovalSubjects> subjects = new EnumMap<>(ApprovalRule.Subject.class);
    private final org.springframework.beans.factory.ObjectProvider<com.pointregister.notification.application.NotificationService> notices;

    public ApprovalService(CrudService cs, AccessService access, PermissionCatalog catalog,
                           com.pointregister.organisation.application.BranchService branches, List<ApprovalSubjects> subjects,
                           org.springframework.beans.factory.ObjectProvider<com.pointregister.notification.application.NotificationService> notices) {
        this.notices = notices;
        this.cs = cs;
        this.access = access;
        this.catalog = catalog;
        this.branches = branches;
        subjects.forEach(s -> this.subjects.put(s.subject(), s));
    }

    public record RuleView(UUID id, ApprovalRule.Subject subjectType, String subjectKind, BigDecimal minValue, int level,
                           String approverRole, String description, boolean active, OffsetDateTime createdAt, long version) {
    }

    public record NewRule(ApprovalRule.Subject subjectType, String subjectKind, BigDecimal minValue, Integer level,
                          String approverRole, String description) {
    }

    /** Only the values sent change; {@code anyRole: true} clears the approver role; {@code version} is the one read. */
    public record RuleChange(Long version, BigDecimal minValue, Integer level, String approverRole, Boolean anyRole,
                             String description, Boolean active) {
    }

    /**
     * One step. In the approvals inbox it also says where the request is: {@code branches} (an exit: its asset's
     * branch; a movement: its origin and destination) and {@code sectorCodes} (its assets' sectors); elsewhere null.
     */
    public record StepView(UUID id, ApprovalRule.Subject subjectType, UUID subjectId, int level, String approverRole,
                           Approval.Status status, UUID requestedByMembershipId, UUID decidedByMembershipId,
                           OffsetDateTime decidedAt, String note, OffsetDateTime createdAt, List<BranchRef> branches,
                           List<String> sectorCodes) {
        StepView where(List<BranchRef> b, List<String> s) {
            return new StepView(id, subjectType, subjectId, level, approverRole, status, requestedByMembershipId,
                    decidedByMembershipId, decidedAt, note, createdAt, b, s);
        }
    }

    public record BranchRef(UUID id, String name) {
    }

    /** Where a request stands and its steps, lowest level first. */
    public record State(ApprovalRules.Outcome outcome, List<StepView> steps) {
    }

    // ---- rules

    /** Every rule, inactive ones too (flagged), by subject, kind and level. */
    public List<RuleView> rules() {
        return ApprovalRule.query(cs.getEm()).whereIsNull(ApprovalRule._deletedAt).list().stream()
                .sorted(Comparator.comparing((ApprovalRule r) -> r.getSubjectType().name())
                        .thenComparing(r -> Objects.toString(r.getSubjectKind(), ""))
                        .thenComparingInt(ApprovalRule::getLevel)
                        .thenComparing(ApprovalRule::getMinValue))
                .map(ApprovalService::view).toList();
    }

    /**
     * Adds a rule. 400 {@code SUBJECT_REQUIRED}, {@code KIND_INVALID}, {@code LEVEL_INVALID}, {@code MIN_VALUE_INVALID},
     * {@code ROLE_INVALID} (unknown, or a role without the subject's approve permission), {@code DESCRIPTION_TOO_LONG};
     * 409 {@code APPROVAL_RULE_EXISTS} (same subject, kind, level and minimum).
     */
    @Transactional
    public RuleView create(NewRule in) {
        if (in.subjectType() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose what the rule is for.", "SUBJECT_REQUIRED");
        String kind = ApprovalRules.kind(in.subjectKind(), KINDS.get(in.subjectType()));
        BigDecimal min = ApprovalRules.minValue(in.minValue());
        int level = ApprovalRules.level(in.level());
        String role = role(in.approverRole(), in.subjectType());
        String description = description(in.description());
        requireUnique(in.subjectType(), kind, level, min, null);
        ApprovalRule r = new ApprovalRule();
        r.setId(JavaUtils.genId());
        r.setOrganisationId(CurrentUser.organisationId());
        r.setSubjectType(in.subjectType());
        r.setSubjectKind(kind);
        r.setMinValue(min);
        r.setLevel(level);
        r.setApproverRole(role);
        r.setDescription(description);
        cs.save(r);
        cs.flush();
        return view(r);
    }

    /** Changes a rule. 404 {@code APPROVAL_RULE_NOT_FOUND}; 400 {@code VERSION_REQUIRED} and as {@link #create}; 409 {@code VERSION_CONFLICT}. */
    @Transactional
    public RuleView update(UUID id, RuleChange in) {
        ApprovalRule r = ApprovalRule.query(cs.getEm()).where(ApprovalRule._id, id).andWhereIsNull(ApprovalRule._deletedAt).execute();
        if (r == null) throw new ApiError(HttpStatus.NOT_FOUND, "Approval rule not found", "APPROVAL_RULE_NOT_FOUND");
        if (in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (in.version() != r.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This rule was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        BigDecimal min = in.minValue() == null ? r.getMinValue() : ApprovalRules.minValue(in.minValue());
        int level = in.level() == null ? r.getLevel() : ApprovalRules.level(in.level());
        String role = Boolean.TRUE.equals(in.anyRole()) ? null
                : in.approverRole() != null ? role(in.approverRole(), r.getSubjectType()) : r.getApproverRole();
        String description = in.description() == null ? r.getDescription() : description(in.description());
        boolean active = in.active() != null ? in.active() : r.isActive();
        if (active) requireUnique(r.getSubjectType(), r.getSubjectKind(), level, min, r.getId());
        r.setMinValue(min);
        r.setLevel(level);
        r.setApproverRole(role);
        r.setDescription(description);
        r.setActive(active);
        cs.save(r);
        cs.flush();
        return view(r);
    }

    // ---- requests (called by the movement and exit workflows, inside their transaction)

    /**
     * Opens the approval of a new request: one PENDING step per level that applies. Returns the state: APPROVED at
     * once when no rule applies.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public State open(ApprovalRule.Subject subject, UUID subjectId, String kind, BigDecimal value) {
        if (!steps(subject, subjectId).isEmpty()) {
            throw new IllegalStateException("The approval of " + subject + " " + subjectId + " is already open");
        }
        List<ApprovalRules.Rule> rules = ApprovalRule.query(cs.getEm())
                .where(ApprovalRule._subjectType, subject)
                .andWhere(ApprovalRule._active, true)
                .andWhereIsNull(ApprovalRule._deletedAt)
                .list().stream()
                .map(r -> new ApprovalRules.Rule(r.getId(), r.getSubjectKind(), r.getMinValue(), r.getLevel(), r.getApproverRole()))
                .toList();
        UUID requester = CurrentUser.membershipId();
        for (ApprovalRules.Step step : ApprovalRules.steps(rules, kind, value)) {
            Approval a = new Approval();
            a.setId(JavaUtils.genId());
            a.setOrganisationId(CurrentUser.organisationId());
            a.setSubjectType(subject);
            a.setSubjectId(subjectId);
            a.setRuleId(step.ruleId());
            a.setLevel(step.level());
            a.setApproverRole(step.approverRole());
            a.setRequestedByMembershipId(requester);
            cs.save(a);
        }
        cs.flush();
        announce(subject, subjectId);
        return state(subject, subjectId);
    }

    /**
     * Decides the lowest pending step. 409 {@code NOTHING_TO_APPROVE} (no pending step), {@code SELF_APPROVAL}; 403
     * {@code APPROVER_ROLE_REQUIRED}; 400 {@code NOTE_TOO_LONG}, {@code NOTE_REQUIRED} (a rejection says why).
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public State decide(ApprovalRule.Subject subject, UUID subjectId, boolean approve, String note) {
        return decide(subject, subjectId, approve, note, null, null);
    }

    /**
     * As {@link #decide(ApprovalRule.Subject, UUID, boolean, String)}, knowing where the request is: the branches and
     * sectors it concerns. A requester may then approve their own request when no other active member could decide the
     * step (the step's role or the Owner, or any role with the approve permission; reaching those branches and every
     * sector), so a one-person organisation is never stuck. Such a decision says so in its note.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public State decide(ApprovalRule.Subject subject, UUID subjectId, boolean approve, String note, Collection<UUID> branchIds,
                        Collection<String> sectorCodes) {
        String n = ApprovalRules.note(note);
        if (!approve && n == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why the request is rejected.", "NOTE_REQUIRED");
        List<Approval> steps = steps(subject, subjectId);
        Approval current = steps.stream().filter(s -> s.getStatus() == Approval.Status.PENDING).findFirst()
                .orElseThrow(() -> new ApiError(HttpStatus.CONFLICT, "There is nothing to approve.", "NOTHING_TO_APPROVE"));
        RequestContext ctx = RequestContext.current();
        boolean own = ctx.membershipId() != null && ctx.membershipId().equals(current.getRequestedByMembershipId());
        boolean nobodyElse = own && branchIds != null && !otherApprover(current, ctx.membershipId(), branchIds, sectorCodes);
        ApprovalRules.requireApprover(current.getApproverRole(), current.getRequestedByMembershipId(), ctx.membershipId(), ctx.role(),
                nobodyElse);
        if (nobodyElse && approve) {
            String self = "Approved by the requester: nobody else can approve this step.";
            n = n == null ? self : ApprovalRules.note(self + " " + n);
        }
        OffsetDateTime now = AppTime.now();
        current.setStatus(approve ? Approval.Status.APPROVED : Approval.Status.REJECTED);
        current.setDecidedByMembershipId(ctx.membershipId());
        current.setDecidedAt(now);
        current.setNote(n);
        cs.save(current);
        if (!approve) {
            for (Approval s : steps) {
                if (s.getStatus() == Approval.Status.PENDING) {
                    s.setStatus(Approval.Status.CANCELLED);
                    cs.save(s);
                }
            }
        }
        cs.flush();
        if (approve) announce(subject, subjectId);
        return state(subject, subjectId);
    }

    /**
     * Tells the people who can decide the request's lowest pending step (its role, or the Owner, or any role with the
     * approve permission; reaching the request's branches and sectors; not the requester) that it waits for them, once
     * per step. Work orders announce their own steps (maintenance notices).
     */
    private boolean wholeLot(Set<UUID> branchIds, Set<String> sectorCodes) {
        var sectors = access.sectorScope();
        if (!sectorCodes.stream().allMatch(sectors::reaches)) return false;
        var reach = access.scope();
        if (reach.all()) return true;
        return new HashSet<>(branches.reachableIds(reach)).containsAll(branchIds);
    }

    private void announce(ApprovalRule.Subject subject, UUID subjectId) {
        if (subject == ApprovalRule.Subject.WORK_ORDER) return;
        Approval next = steps(subject, subjectId).stream().filter(s -> s.getStatus() == Approval.Status.PENDING).findFirst().orElse(null);
        com.pointregister.notification.application.NotificationService publisher = notices.getIfAvailable();
        if (next == null || publisher == null) return;
        String permission = APPROVE_PERMISSION.get(subject);
        List<String> roles = catalog.all().entrySet().stream().filter(e -> e.getValue().contains(permission)).map(Map.Entry::getKey)
                .filter(role -> next.getApproverRole() == null || role.equals(next.getApproverRole()) || "OWNER".equals(role)).toList();
        ApprovalSubjects where = subjects.get(subject);
        Set<UUID> branchIds = where == null ? Set.of() : where.branchesOf(List.of(subjectId)).getOrDefault(subjectId, Set.of());
        Set<String> sectorCodes = where == null ? Set.of() : where.sectorsOf(List.of(subjectId)).getOrDefault(subjectId, Set.of());
        UUID org = next.getOrganisationId();
        List<UUID> people = new ArrayList<>(access.inReach(org, roles, null, branchIds, sectorCodes));
        // a disposal is opened only by those who reach its whole lot
        if (subject == ApprovalRule.Subject.DISPOSAL) {
            for (UUID b : branchIds) {
                if (people.isEmpty()) break;
                people.retainAll(access.inReach(org, roles, people, List.of(b), sectorCodes));
            }
        }
        people.removeIf(m -> m.equals(next.getRequestedByMembershipId()));
        if (people.isEmpty()) return;
        String what = switch (subject) {
            case MOVEMENT -> "A movement";
            case EXIT -> "An asset exit";
            case DISPOSAL -> "A disposal";
            case WORK_ORDER -> "A work order";
        };
        publisher.publish(com.pointregister.notification.application.NotificationService.Event.of("APPROVAL_NEEDED", org, people,
                        what + " waits for your approval (level " + next.getLevel() + ")",
                        what + " needs a decision at approval level " + next.getLevel() + ". Open your approvals to approve or reject it.")
                .about("approval", next.getId(), "/approvals").branch(branchIds.size() == 1 ? branchIds.iterator().next() : null)
                .once("APPROVAL:" + next.getId()));
    }

    /**
     * A new round for a request decided or withdrawn before (a work order whose estimate went up): the earlier steps
     * are set aside (pending ones cancelled first, then all kept out of the state) and the levels that apply now are
     * opened, as {@link #open}.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public State reopen(ApprovalRule.Subject subject, UUID subjectId, String kind, BigDecimal value) {
        OffsetDateTime now = AppTime.now();
        for (Approval s : steps(subject, subjectId)) {
            if (s.getStatus() == Approval.Status.PENDING) s.setStatus(Approval.Status.CANCELLED);
            s.setDeletedAt(now);
            cs.save(s);
        }
        cs.flush();
        return open(subject, subjectId, kind, value);
    }

    /** Cancels the pending steps of a withdrawn request. */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void cancel(ApprovalRule.Subject subject, UUID subjectId) {
        for (Approval s : steps(subject, subjectId)) {
            if (s.getStatus() == Approval.Status.PENDING) {
                s.setStatus(Approval.Status.CANCELLED);
                cs.save(s);
            }
        }
        cs.flush();
    }

    /** Where a request stands. */
    public State state(ApprovalRule.Subject subject, UUID subjectId) {
        List<Approval> steps = steps(subject, subjectId);
        return new State(ApprovalRules.outcome(steps.stream().map(Approval::getStatus).toList()),
                steps.stream().map(ApprovalService::view).toList());
    }

    /**
     * The steps waiting for the caller: the lowest pending step of each request, for their role (or any role), not of
     * their own requests, of subjects their role may approve, and of requests at a branch they reach. The workflows
     * check reach again when the step is decided.
     */
    public List<StepView> waitingForMe() {
        return waitingForMe(null);
    }

    /**
     * As above, of requests at {@code branchId} or a branch below it (the active branch; 404 {@code BRANCH_NOT_FOUND}
     * when out of reach): a movement from or to there, an exit of an asset there.
     */
    public List<StepView> waitingForMe(UUID branchId) {
        return waitingForMe(branchId, null);
    }

    /** As above, of requests concerning assets of {@code sector} (the active sector; 404 {@code SECTOR_NOT_FOUND}). */
    public List<StepView> waitingForMe(UUID branchId, String sector) {
        String code = sector == null || sector.isBlank() ? null : sector.strip().toUpperCase(Locale.ROOT);
        if (code != null) access.requireSector(code);
        Set<UUID> allowed = allowedBranches(branchId);
        RequestContext ctx = RequestContext.current();
        List<StepView> out = new ArrayList<>();
        Map<String, Approval> lowest = new LinkedHashMap<>();
        for (Approval a : Approval.query(cs.getEm()).where(Approval._status, Approval.Status.PENDING).orderByAsc(Approval._createdAt).list()) {
            lowest.merge(a.getSubjectType() + ":" + a.getSubjectId(), a, (x, y) -> x.getLevel() <= y.getLevel() ? x : y);
        }
        for (Approval a : lowest.values()) {
            if (!access.can(APPROVE_PERMISSION.get(a.getSubjectType()))) continue;
            if (ctx.membershipId() != null && ctx.membershipId().equals(a.getRequestedByMembershipId())) continue;
            if (a.getApproverRole() != null && !a.getApproverRole().equals(ctx.role()) && !"OWNER".equals(ctx.role())) continue;
            out.add(view(a));
        }
        if (out.isEmpty()) return out;
        Map<UUID, Set<UUID>> where = new HashMap<>();
        Map<UUID, Set<String>> sectorsOf = new HashMap<>();
        for (ApprovalRule.Subject subject : ApprovalRule.Subject.values()) {
            List<UUID> ids = out.stream().filter(v -> v.subjectType() == subject).map(StepView::subjectId).toList();
            ApprovalSubjects owner = subjects.get(subject);
            if (ids.isEmpty() || owner == null) continue;
            where.putAll(owner.branchesOf(ids));
            sectorsOf.putAll(owner.sectorsOf(ids));
        }
        Set<UUID> branchIds = new HashSet<>();
        where.values().forEach(branchIds::addAll);
        Map<UUID, String> names = new HashMap<>();
        if (!branchIds.isEmpty()) {
            cs.sql("SELECT id, name FROM branch WHERE organisation_id = :org AND id IN (:ids)")
                    .param("org", CurrentUser.organisationId())
                    .param("ids", List.copyOf(branchIds))
                    .list(r -> new Object[]{r.get(0), r.get(1)})
                    .forEach(r -> names.put((UUID) r[0], (String) r[1]));
        }
        return out.stream()
                .filter(v -> allowed == null || where.getOrDefault(v.subjectId(), Set.of()).stream().anyMatch(allowed::contains))
                // a disposal's lot: every branch and sector within reach, or it is not the caller's to decide
                .filter(v -> v.subjectType() != ApprovalRule.Subject.DISPOSAL || wholeLot(where.getOrDefault(v.subjectId(), Set.of()),
                        sectorsOf.getOrDefault(v.subjectId(), Set.of())))
                .filter(v -> code == null || sectorsOf.getOrDefault(v.subjectId(), Set.of()).contains(code))
                .map(v -> v.where(
                        where.getOrDefault(v.subjectId(), Set.of()).stream().map(b -> new BranchRef(b, names.get(b)))
                                .sorted(Comparator.comparing(b -> Objects.toString(b.name(), ""))).toList(),
                        sectorsOf.getOrDefault(v.subjectId(), Set.of()).stream().sorted().toList()))
                .toList();
    }

    /**
     * The branches whose requests the inbox shows: those the person reaches, narrowed to {@code branchId} and those
     * below it; null for every branch (an unlimited person, no branch asked for).
     */
    private Set<UUID> allowedBranches(UUID branchId) {
        var scope = access.scope();
        Set<UUID> reach = scope.all() ? null : new HashSet<>(branches.reachableIds(scope));
        if (branchId == null) return reach;
        String path;
        try {
            path = branches.getReachable(branchId).getPath();
        } catch (ApiError e) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Branch not found", "BRANCH_NOT_FOUND");
        }
        Set<UUID> subtree = new HashSet<>(cs.sql("SELECT id FROM branch WHERE organisation_id = :org AND path <@ CAST(:path AS ltree)")
                .param("org", CurrentUser.organisationId())
                .param("path", path)
                .list(r -> (UUID) r.get(0)));
        if (reach != null) subtree.retainAll(reach);
        return subtree;
    }

    // ---- helpers

    /** Whether an active member other than {@code me} could decide this step for these branches and sectors. */
    private boolean otherApprover(Approval step, UUID me, Collection<UUID> branchIds, Collection<String> sectorCodes) {
        List<UUID> others = access.recipients(step.getOrganisationId(), APPROVE_PERMISSION.get(step.getSubjectType()), branchIds,
                sectorCodes, List.of()).stream().map(AccessService.Recipient::membershipId).filter(id -> !id.equals(me)).toList();
        if (others.isEmpty()) return false;
        if (step.getApproverRole() == null) return true;
        Long n = cs.sql("""
                        SELECT count(*) FROM membership WHERE organisation_id = :org AND id IN (:ids)
                        AND role_code IN (:role, 'OWNER')""")
                .param("org", step.getOrganisationId())
                .param("ids", others)
                .param("role", step.getApproverRole())
                .scalar(Long.class);
        return n != null && n > 0;
    }

    private List<Approval> steps(ApprovalRule.Subject subject, UUID subjectId) {
        return Approval.query(cs.getEm()).where(Approval._subjectType, subject).andWhere(Approval._subjectId, subjectId)
                .andWhereIsNull(Approval._deletedAt).orderByAsc(Approval._level).list();
    }

    private String role(String role, ApprovalRule.Subject subject) {
        if (role == null || role.isBlank()) return null;
        String r = role.trim().toUpperCase(Locale.ROOT);
        if (!catalog.all().containsKey(r) || !catalog.has(r, APPROVE_PERMISSION.get(subject))) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose a role that may approve " + subject.name().toLowerCase(Locale.ROOT) + "s.",
                    "ROLE_INVALID");
        }
        return r;
    }

    private static String description(String description) {
        if (description == null || description.isBlank()) return null;
        String d = description.trim();
        if (d.length() > 500) throw new ApiError(HttpStatus.BAD_REQUEST, "A description is at most 500 characters.", "DESCRIPTION_TOO_LONG");
        return d;
    }

    private void requireUnique(ApprovalRule.Subject subject, String kind, int level, BigDecimal min, UUID self) {
        boolean taken = ApprovalRule.query(cs.getEm()).where(ApprovalRule._subjectType, subject).andWhere(ApprovalRule._active, true)
                .andWhereIsNull(ApprovalRule._deletedAt).list().stream()
                .anyMatch(r -> !r.getId().equals(self) && Objects.equals(r.getSubjectKind(), kind) && r.getLevel() == level
                        && r.getMinValue().compareTo(min) == 0);
        if (taken) {
            throw new ApiError(HttpStatus.CONFLICT, "There is already a rule for this, at this level and value.", "APPROVAL_RULE_EXISTS");
        }
    }

    private static RuleView view(ApprovalRule r) {
        return new RuleView(r.getId(), r.getSubjectType(), r.getSubjectKind(), r.getMinValue(), r.getLevel(), r.getApproverRole(),
                r.getDescription(), r.isActive(), r.getCreatedAt(), r.getVersion());
    }

    private static StepView view(Approval a) {
        return new StepView(a.getId(), a.getSubjectType(), a.getSubjectId(), a.getLevel(), a.getApproverRole(), a.getStatus(),
                a.getRequestedByMembershipId(), a.getDecidedByMembershipId(), a.getDecidedAt(), a.getNote(), a.getCreatedAt(), null, null);
    }
}
