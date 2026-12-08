package com.pointregister.energy.application;

import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.domain.Asset;
import com.pointregister.energy.domain.HseAction;
import com.pointregister.energy.domain.HseRound;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.inspection.application.InspectionService;
import com.pointregister.inspection.domain.Inspection;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.*;

/**
 * HSE inspections (HSE_INSPECTIONS): rounds that inspect an asset or a location with an HSE checklist every so many
 * days (each due, overdue or done; the inspections are the shared checklists'), corrective actions raised from failed
 * items or on their own, and how a branch stands. Answers 404 FEATURE_NOT_ENABLED to an organisation whose sectors do
 * not include it.
 */
@Service
@Transactional(readOnly = true)
public class HseService {
    static final String FEATURE = "HSE_INSPECTIONS";
    static final String KIND = "HSE";
    static final String CONTEXT = "HSE_ROUND";
    private static final String COUNTER = "HSE";
    private static final ZoneId ZONE = ZoneId.of("Africa/Accra");
    private static final int MAX_ROWS = 5000;
    private static final int SUMMARY_DAYS = 90;

    private final CrudService cs;
    private final EnergyScope scope;
    private final AssetLedger ledger;
    private final BranchService branches;
    private final InspectionService inspections;
    private final OrgCounters counters;

    public HseService(CrudService cs, EnergyScope scope, AssetLedger ledger, BranchService branches, InspectionService inspections,
                      OrgCounters counters) {
        this.cs = cs;
        this.scope = scope;
        this.ledger = ledger;
        this.branches = branches;
        this.inspections = inspections;
        this.counters = counters;
    }

    // ---- views and requests

    /** {@code subject*}: the asset's code and name, or the location's name; {@code lastDone}: the last completed inspection. */
    public record RoundView(UUID id, String name, UUID branchId, String branchName, UUID assetId, UUID locationId, String subjectCode, String subjectName,
                            UUID templateId, String templateName, int everyDays, LocalDate startsOn, boolean active, LocalDate nextDue,
                            EnergyRules.RoundState state, UUID lastInspectionId, OffsetDateTime lastDone, Inspection.Result lastResult, int openActions,
                            String note, long version) {
    }

    /** {@code truncated}: more than 5000 rounds were in reach. */
    public record RoundList(Map<EnergyRules.RoundState, Integer> states, boolean truncated, List<RoundView> rounds) {
    }

    /** One of {@code assetId} or {@code locationId}; {@code name}: the checklist's and the subject's by default; {@code startsOn}: today. */
    public record RoundIn(UUID assetId, UUID locationId, UUID templateId, String name, Integer everyDays, LocalDate startsOn, String note) {
    }

    /** Only the values sent change; {@code clearNote} empties the note. */
    public record RoundChangeIn(Long version, String name, Integer everyDays, LocalDate startsOn, Boolean active, String note, Boolean clearNote) {
    }

    public record ActionView(UUID id, String number, UUID branchId, String branchName, UUID assetId, UUID locationId, String subjectCode,
                             String subjectName, UUID inspectionId, String inspectionNumber, String itemKey, String title, EnergyRules.Severity severity,
                             UUID ownerMembershipId, String ownerName, LocalDate dueOn, HseAction.Status status, EnergyRules.ActionState state,
                             OffsetDateTime closedAt, String closedNote, String note, OffsetDateTime createdAt, long version) {
    }

    /** The page asked for, and how many (by the filters other than the state) are in each state; {@code truncated}: past 5000. */
    public record ActionList(Map<EnergyRules.ActionState, Integer> states, boolean truncated, PagedResult<ActionView> page) {
    }

    /**
     * One of {@code assetId}, {@code locationId} or {@code branchId} (an action for the whole branch); {@code dueOn}: by
     * the severity when not given (critical 1 day, high 7, medium 30, low 90).
     */
    public record ActionIn(UUID assetId, UUID locationId, UUID branchId, String title, EnergyRules.Severity severity, UUID ownerMembershipId,
                           String ownerName, LocalDate dueOn, String note) {
    }

    /** For each failed item of the inspection not actioned yet: these values, the item's label as the title. */
    public record FromInspectionIn(EnergyRules.Severity severity, UUID ownerMembershipId, String ownerName, LocalDate dueOn) {
    }

    /**
     * Only the values sent change. A member as owner takes their name unless one is sent; a name alone is an owner who
     * is not a member. {@code clearOwner} / {@code clearNote} empty them.
     */
    public record ActionChangeIn(Long version, String title, EnergyRules.Severity severity, UUID ownerMembershipId, String ownerName, LocalDate dueOn,
                                 Boolean clearOwner, String note, Boolean clearNote) {
    }

    public enum Outcome { DONE, CANCELLED }

    /** {@code note}: what was done; needed to cancel. */
    public record CloseIn(Long version, Outcome outcome, String note) {
    }

    public record BranchLine(UUID branchId, String branchName, int rounds, int overdueRounds, int openActions, int overdueActions, int inspections,
                             int passed, BigDecimal passRate) {
    }

    /** Rounds by state, open actions by severity and state, and the HSE inspections completed in the last 90 days. */
    public record Summary(Map<EnergyRules.RoundState, Integer> rounds, Map<EnergyRules.Severity, Integer> openBySeverity, int openActions,
                          int overdueActions, int inspections, int passed, BigDecimal passRate, List<BranchLine> byBranch) {
    }

    // ---- rounds

    /** {@code GET /energy/hse/rounds}: rounds in reach, the soonest due first; by state, search, branch and sector switcher. */
    public RoundList rounds(EnergyRules.RoundState state, String q, UUID branchId, String sector) {
        scope.require(FEATURE, "HSE inspections");
        List<RoundView> all = roundRows(q, branchId, sector, null);
        Map<EnergyRules.RoundState, Integer> states = new EnumMap<>(EnergyRules.RoundState.class);
        for (EnergyRules.RoundState s : EnergyRules.RoundState.values()) states.put(s, 0);
        all.forEach(r -> states.merge(r.state(), 1, Integer::sum));
        return new RoundList(states, all.size() >= MAX_ROWS, state == null ? all : all.stream().filter(r -> r.state() == state).toList());
    }

    /** {@code GET /energy/hse/rounds/{id}}. 404 {@code ROUND_NOT_FOUND}. */
    public RoundView round(UUID id) {
        scope.require(FEATURE, "HSE inspections");
        return roundView(roundEntity(id).getId());
    }

    /**
     * {@code POST /energy/hse/rounds}. 400 {@code SUBJECT_REQUIRED}, {@code TEMPLATE_REQUIRED}, {@code TEMPLATE_NOT_HSE},
     * {@code TEMPLATE_INACTIVE}, {@code INTERVAL_INVALID}, {@code TEXT_TOO_LONG}; 404 {@code ASSET_NOT_FOUND},
     * {@code LOCATION_NOT_FOUND}, {@code TEMPLATE_NOT_FOUND}; 409 {@code ROUND_EXISTS}, {@code ASSET_NOT_AVAILABLE}.
     */
    @Transactional
    public RoundView createRound(RoundIn in) {
        scope.require(FEATURE, "HSE inspections");
        if (in == null || (in.assetId() == null) == (in.locationId() == null)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose an asset or a location to inspect.", "SUBJECT_REQUIRED");
        }
        UUID branch;
        String subject;
        if (in.assetId() != null) {
            AssetLedger.AssetRef a = ledger.reachable(in.assetId());
            if (a.status() == Asset.Status.DISPOSED || a.status() == Asset.Status.TRANSFERRED_OUT) {
                throw new ApiError(HttpStatus.CONFLICT, (a.code() == null ? a.name() : a.code()) + " has left the register.", "ASSET_NOT_AVAILABLE");
            }
            branch = a.branchId();
            subject = a.code() == null ? a.name() : a.code();
        } else {
            branch = scope.locationBranch(in.locationId());
            subject = cs.sql("SELECT name FROM location WHERE id = :id").param("id", in.locationId()).scalar(String.class);
        }
        if (in.templateId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the HSE checklist.", "TEMPLATE_REQUIRED");
        InspectionService.TemplateView template = requireTemplate(in.templateId());
        int every = interval(in.everyDays());
        String name = EnergyRules.text(in.name(), 120);
        String note = EnergyRules.text(in.note(), 1000);
        UUID subjectId = in.assetId() != null ? in.assetId() : in.locationId();
        // the subject's row first: two rounds of one checklist for it queue, and the second finds the first
        if (in.assetId() != null) ledger.lockCurrent(in.assetId());
        else cs.sql("SELECT id FROM location WHERE id = :id FOR UPDATE").param("id", in.locationId()).list(x -> x.get(0));
        Long taken = cs.sql("""
                        SELECT count(*) FROM hse_round WHERE template_id = :t AND coalesce(asset_id, location_id) = :s AND deleted_at IS NULL""")
                .param("t", template.id()).param("s", subjectId).scalar(Long.class);
        if (taken != null && taken > 0) {
            throw new ApiError(HttpStatus.CONFLICT, subject + " already has a round of " + template.name() + ".", "ROUND_EXISTS");
        }
        HseRound r = new HseRound();
        r.setId(JavaUtils.genId());
        r.setOrganisationId(CurrentUser.organisationId());
        r.setBranchId(branch);
        r.setAssetId(in.assetId());
        r.setLocationId(in.locationId());
        r.setTemplateId(template.id());
        r.setName(name != null ? name : cut(template.name() + ": " + subject, 120));
        r.setEveryDays(every);
        r.setStartsOn(in.startsOn() == null ? AppTime.today() : in.startsOn());
        r.setActive(true);
        r.setNote(note);
        cs.save(r);
        cs.flush();
        return roundView(r.getId());
    }

    /**
     * {@code PATCH /energy/hse/rounds/{id}}: its name, interval, start, paused or running. 400 {@code VERSION_REQUIRED},
     * {@code INTERVAL_INVALID}, {@code TEXT_TOO_LONG}; 404 {@code ROUND_NOT_FOUND}; 409 {@code VERSION_CONFLICT}.
     */
    @Transactional
    public RoundView changeRound(UUID id, RoundChangeIn in) {
        scope.require(FEATURE, "HSE inspections");
        HseRound r = roundEntity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        String name = EnergyRules.text(in.name(), 120);
        String note = EnergyRules.text(in.note(), 1000);
        Integer every = in.everyDays() == null ? null : interval(in.everyDays());
        lock(r, in.version());
        if (name != null) r.setName(name);
        if (every != null) r.setEveryDays(every);
        if (in.startsOn() != null) r.setStartsOn(in.startsOn());
        if (in.active() != null) r.setActive(in.active());
        if (note != null) r.setNote(note);
        if (Boolean.TRUE.equals(in.clearNote())) r.setNote(null);
        cs.save(r);
        cs.flush();
        return roundView(r.getId());
    }

    /**
     * {@code POST /energy/hse/rounds/{id}/start}: the round's inspection begun with its checklist (answered and completed
     * through {@code /inspections}). 404 {@code ROUND_NOT_FOUND}; 409 {@code ROUND_PAUSED}, {@code INSPECTION_OPEN} (one
     * of this round is in progress), and the inspection's own refusals.
     */
    @Transactional
    public InspectionService.InspectionView start(UUID id) {
        scope.require(FEATURE, "HSE inspections");
        HseRound r = roundEntity(id);
        cs.getEm().refresh(r, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (!r.isActive()) throw new ApiError(HttpStatus.CONFLICT, "This round is paused.", "ROUND_PAUSED");
        UUID open = cs.sql("""
                        SELECT id FROM inspection WHERE context_type = :ctx AND context_id = :id AND status = 'IN_PROGRESS' AND deleted_at IS NULL
                        LIMIT 1""").param("ctx", CONTEXT).param("id", r.getId()).scalar(UUID.class);
        if (open != null) {
            throw new ApiError(HttpStatus.CONFLICT, "An inspection of this round is in progress: finish or cancel it.", "INSPECTION_OPEN",
                    Map.of("inspectionId", open));
        }
        return inspections.start(new InspectionService.StartIn(r.getTemplateId(), r.getAssetId(), r.getLocationId(), null, CONTEXT, r.getId()));
    }

    // ---- actions

    /**
     * {@code GET /energy/hse/actions}: actions in reach, the soonest due first; by state, severity, asset, location, inspection,
     * search ({@code q}: number, title, owner), branch and sector switcher.
     */
    public ActionList actions(EnergyRules.ActionState state, EnergyRules.Severity severity, UUID assetId, UUID locationId, UUID inspectionId, String q,
                              UUID branchId, String sector, Pageable pageable) {
        scope.require(FEATURE, "HSE inspections");
        List<ActionView> all = actionRows(severity, assetId, locationId, inspectionId, q, branchId, sector, null);
        Map<EnergyRules.ActionState, Integer> states = new EnumMap<>(EnergyRules.ActionState.class);
        for (EnergyRules.ActionState s : EnergyRules.ActionState.values()) states.put(s, 0);
        all.forEach(a -> states.merge(a.state(), 1, Integer::sum));
        List<ActionView> shown = state == null ? all : all.stream().filter(a -> a.state() == state).toList();
        return new ActionList(states, all.size() >= MAX_ROWS, Pagination.page(shown, pageable));
    }

    /** {@code GET /energy/hse/actions/{id}}. 404 {@code ACTION_NOT_FOUND}. */
    public ActionView action(UUID id) {
        scope.require(FEATURE, "HSE inspections");
        return actionView(actionEntity(id).getId());
    }

    /**
     * {@code POST /energy/hse/actions}: an action of an asset, a location or a whole branch. 400 {@code SUBJECT_REQUIRED},
     * {@code TITLE_REQUIRED}, {@code TEXT_TOO_LONG}; 404 {@code ASSET_NOT_FOUND}, {@code LOCATION_NOT_FOUND},
     * {@code BRANCH_NOT_FOUND}, {@code MEMBER_NOT_FOUND}.
     */
    @Transactional
    public ActionView createAction(ActionIn in) {
        scope.require(FEATURE, "HSE inspections");
        int subjects = in == null ? 0 : (in.assetId() != null ? 1 : 0) + (in.locationId() != null ? 1 : 0) + (in.branchId() != null ? 1 : 0);
        if (subjects != 1) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose one asset, location or branch.", "SUBJECT_REQUIRED");
        UUID branch = in.assetId() != null ? ledger.reachable(in.assetId()).branchId()
                : in.locationId() != null ? scope.locationBranch(in.locationId()) : branches.getReachable(in.branchId()).getId();
        String title = EnergyRules.text(in.title(), 200);
        if (title == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say what is to be put right.", "TITLE_REQUIRED");
        HseAction a = newAction(branch, in.assetId(), in.locationId(), null, null, title, in.severity(), in.ownerMembershipId(), in.ownerName(),
                in.dueOn(), EnergyRules.text(in.note(), 1000));
        return actionView(a.getId());
    }

    /**
     * {@code POST /energy/hse/actions/from-inspection/{inspectionId}}: an action for each failed item of a completed
     * HSE inspection not actioned yet (none when all are). 400 {@code INSPECTION_NOT_HSE}; 404 {@code INSPECTION_NOT_FOUND},
     * {@code MEMBER_NOT_FOUND}; 409
     * {@code INSPECTION_NOT_COMPLETED}.
     */
    @Transactional
    public List<ActionView> fromInspection(UUID inspectionId, FromInspectionIn in) {
        scope.require(FEATURE, "HSE inspections");
        InspectionService.InspectionView v = inspections.get(inspectionId);
        if (!KIND.equals(v.kind())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Only HSE inspections raise HSE actions.", "INSPECTION_NOT_HSE");
        }
        if (v.status() != Inspection.Status.COMPLETED) {
            throw new ApiError(HttpStatus.CONFLICT, "Complete the inspection first.", "INSPECTION_NOT_COMPLETED");
        }
        FromInspectionIn with = in == null ? new FromInspectionIn(null, null, null, null) : in;
        // the inspection's row first: two requests for it queue, and the second finds the items actioned
        cs.sql("SELECT id FROM inspection WHERE id = :id FOR UPDATE").param("id", v.id()).list(r -> r.get(0));
        Set<String> done = new HashSet<>(cs.sql("SELECT item_key FROM hse_action WHERE inspection_id = :id AND item_key IS NOT NULL AND deleted_at IS NULL")
                .param("id", v.id()).list(r -> r.getString(0)));
        Map<String, String> labels = new HashMap<>();
        v.items().forEach(i -> labels.put(i.key(), i.label()));
        UUID branch = v.branchId();
        UUID asset = v.subjectType() == Inspection.SubjectType.ASSET ? v.assetId() : null;
        UUID location = v.subjectType() == Inspection.SubjectType.LOCATION ? v.locationId() : null;
        List<UUID> made = new ArrayList<>();
        for (InspectionService.AnswerView answer : v.answers()) {
            if (!Boolean.FALSE.equals(answer.passed()) || done.contains(answer.key())) continue;
            String label = labels.getOrDefault(answer.key(), answer.key());
            String title = cut(label + (answer.note() == null || answer.note().isBlank() ? "" : ": " + answer.note().strip()), 200);
            made.add(newAction(branch, asset, location, v.id(), answer.key(), title, with.severity() == null ? EnergyRules.Severity.HIGH : with.severity(),
                    with.ownerMembershipId(), with.ownerName(), with.dueOn(), null).getId());
        }
        return made.stream().map(this::actionView).toList();
    }

    /**
     * {@code PATCH /energy/hse/actions/{id}}: an open action's title, severity, owner or due date. 400
     * {@code VERSION_REQUIRED}, {@code TEXT_TOO_LONG}; 404 {@code ACTION_NOT_FOUND}, {@code MEMBER_NOT_FOUND}; 409
     * {@code VERSION_CONFLICT}, {@code ACTION_CLOSED}.
     */
    @Transactional
    public ActionView changeAction(UUID id, ActionChangeIn in) {
        scope.require(FEATURE, "HSE inspections");
        HseAction a = actionEntity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        String title = EnergyRules.text(in.title(), 200);
        String owner = EnergyRules.text(in.ownerName(), 120);
        String note = EnergyRules.text(in.note(), 1000);
        String memberName = in.ownerMembershipId() == null ? null : memberName(in.ownerMembershipId());
        lock(a, in.version());
        if (a.getStatus() != HseAction.Status.OPEN) throw new ApiError(HttpStatus.CONFLICT, "This action is closed.", "ACTION_CLOSED");
        if (title != null) a.setTitle(title);
        if (in.severity() != null) a.setSeverity(HseAction.Severity.valueOf(in.severity().name()));
        if (Boolean.TRUE.equals(in.clearOwner())) {
            a.setOwnerMembershipId(null);
            a.setOwnerName(null);
        }
        if (in.ownerMembershipId() != null) {
            a.setOwnerMembershipId(in.ownerMembershipId());
            a.setOwnerName(owner != null ? owner : memberName);
        } else if (owner != null) {
            a.setOwnerMembershipId(null);
            a.setOwnerName(owner);
        }
        if (in.dueOn() != null) a.setDueOn(in.dueOn());
        if (note != null) a.setNote(note);
        if (Boolean.TRUE.equals(in.clearNote())) a.setNote(null);
        cs.save(a);
        cs.flush();
        return actionView(a.getId());
    }

    /**
     * {@code POST /energy/hse/actions/{id}/close}: done, or cancelled with a reason. 400 {@code VERSION_REQUIRED},
     * {@code OUTCOME_REQUIRED}, {@code REASON_REQUIRED}, {@code TEXT_TOO_LONG}; 404 {@code ACTION_NOT_FOUND}; 409
     * {@code VERSION_CONFLICT}, {@code ACTION_CLOSED}.
     */
    @Transactional
    public ActionView close(UUID id, CloseIn in) {
        scope.require(FEATURE, "HSE inspections");
        HseAction a = actionEntity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (in.outcome() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say whether it was done or cancelled.", "OUTCOME_REQUIRED");
        String note = EnergyRules.text(in.note(), 1000);
        if (in.outcome() == Outcome.CANCELLED && note == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Say why it is cancelled.", "REASON_REQUIRED");
        }
        lock(a, in.version());
        if (a.getStatus() != HseAction.Status.OPEN) throw new ApiError(HttpStatus.CONFLICT, "This action is closed.", "ACTION_CLOSED");
        a.setStatus(in.outcome() == Outcome.DONE ? HseAction.Status.DONE : HseAction.Status.CANCELLED);
        a.setClosedAt(AppTime.now());
        a.setClosedNote(note);
        cs.save(a);
        cs.flush();
        return actionView(a.getId());
    }

    // ---- summary

    /** {@code GET /energy/hse/summary}: rounds by state, open actions, and the last 90 days' HSE inspections, by branch. */
    public Summary summary(UUID branchId, String sector) {
        scope.require(FEATURE, "HSE inspections");
        List<RoundView> rounds = roundRows(null, branchId, sector, null);
        List<ActionView> actions = actionRows(null, null, null, null, null, branchId, sector, null).stream()
                .filter(a -> a.state() == EnergyRules.ActionState.OPEN || a.state() == EnergyRules.ActionState.OVERDUE).toList();
        Map<String, Object> p = new HashMap<>();
        String where = scope.scopeOn("i.branch_id", "i.sector_code", true, branchId, sector, p);
        var q = cs.sql("""
                SELECT i.branch_id, count(*), count(*) FILTER (WHERE i.result = 'PASS') FROM inspection i
                WHERE i.organisation_id = :org AND i.deleted_at IS NULL AND i.kind = :kind AND i.status = 'COMPLETED' AND i.completed_at >= :since"""
                + where + " GROUP BY i.branch_id").param("org", CurrentUser.organisationId()).param("kind", KIND)
                .param("since", AppTime.now().minusDays(SUMMARY_DAYS));
        p.forEach(q::param);
        Map<UUID, int[]> done = new HashMap<>();
        q.list(r -> done.put((UUID) r.get(0), new int[]{((Number) r.get(1)).intValue(), ((Number) r.get(2)).intValue()}));

        Map<EnergyRules.RoundState, Integer> byState = new EnumMap<>(EnergyRules.RoundState.class);
        for (EnergyRules.RoundState s : EnergyRules.RoundState.values()) byState.put(s, 0);
        rounds.forEach(r -> byState.merge(r.state(), 1, Integer::sum));
        Map<EnergyRules.Severity, Integer> bySeverity = new EnumMap<>(EnergyRules.Severity.class);
        for (EnergyRules.Severity s : EnergyRules.Severity.values()) bySeverity.put(s, 0);
        actions.forEach(a -> bySeverity.merge(a.severity(), 1, Integer::sum));

        Map<UUID, String> names = new HashMap<>();
        Set<UUID> ids = new LinkedHashSet<>();
        rounds.forEach(r -> { ids.add(r.branchId()); names.put(r.branchId(), r.branchName()); });
        actions.forEach(a -> { ids.add(a.branchId()); names.put(a.branchId(), a.branchName()); });
        ids.addAll(done.keySet());
        if (!done.isEmpty()) {
            cs.sql("SELECT id, name FROM branch WHERE id IN (:ids)").param("ids", List.copyOf(done.keySet()))
                    .list(r -> names.put((UUID) r.get(0), r.getString(1)));
        }
        List<BranchLine> lines = new ArrayList<>();
        int total = 0, passed = 0;
        for (UUID b : ids) {
            int[] d = done.getOrDefault(b, new int[2]);
            total += d[0];
            passed += d[1];
            lines.add(new BranchLine(b, names.get(b), (int) rounds.stream().filter(r -> r.branchId().equals(b)).count(),
                    (int) rounds.stream().filter(r -> r.branchId().equals(b) && r.state() == EnergyRules.RoundState.OVERDUE).count(),
                    (int) actions.stream().filter(a -> a.branchId().equals(b)).count(),
                    (int) actions.stream().filter(a -> a.branchId().equals(b) && a.state() == EnergyRules.ActionState.OVERDUE).count(),
                    d[0], d[1], EnergyRules.passRate(d[1], d[0])));
        }
        lines.sort(Comparator.comparing(BranchLine::overdueRounds).thenComparing(BranchLine::overdueActions).reversed()
                .thenComparing(BranchLine::branchName, Comparator.nullsLast(Comparator.naturalOrder())));
        return new Summary(byState, bySeverity, actions.size(),
                (int) actions.stream().filter(a -> a.state() == EnergyRules.ActionState.OVERDUE).count(), total, passed,
                EnergyRules.passRate(passed, total), lines);
    }

    // ---- helpers

    private static final String ROUND_SELECT = """
            SELECT r.id, r.name, b.id, b.name, r.asset_id, r.location_id, coalesce(a.code, ''), coalesce(a.name, l.name), r.template_id, t.name,
                   r.every_days, r.starts_on, r.active, r.note, r.version, last.id, last.completed_at, last.result,
                   (SELECT count(*) FROM hse_action x WHERE x.deleted_at IS NULL AND x.status = 'OPEN'
                      AND (x.asset_id = r.asset_id OR x.location_id = r.location_id))
            FROM hse_round r LEFT JOIN asset a ON a.id = r.asset_id LEFT JOIN location l ON l.id = r.location_id
            JOIN branch b ON b.id = coalesce(a.branch_id, r.branch_id) JOIN inspection_template t ON t.id = r.template_id
            LEFT JOIN LATERAL (SELECT i.id, i.completed_at, i.result FROM inspection i
                               WHERE i.template_id = r.template_id AND i.status = 'COMPLETED' AND i.deleted_at IS NULL
                                 AND (i.asset_id = r.asset_id OR i.location_id = r.location_id)
                               ORDER BY i.completed_at DESC LIMIT 1) last ON true""";

    private List<RoundView> roundRows(String q, UUID branchId, String sector, UUID only) {
        Map<String, Object> p = new HashMap<>();
        String where = only == null ? scope.scopeOn("coalesce(a.branch_id, r.branch_id)", "a.sector_code", true, branchId, sector, p) : " AND r.id = :only";
        String like = q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(Locale.ROOT) + "%";
        var query = cs.sql(ROUND_SELECT + " WHERE r.organisation_id = :org AND r.deleted_at IS NULL" + where
                + (only == null ? " AND (r.asset_id IS NULL OR a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT'))" : "")
                + (like == null ? "" : " AND (lower(r.name) LIKE :q OR lower(coalesce(a.code, '')) LIKE :q OR lower(coalesce(a.name, l.name)) LIKE :q)")
                + " LIMIT " + MAX_ROWS).param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (only != null) query.param("only", only);
        if (like != null) query.param("q", like);
        LocalDate today = AppTime.today();
        List<RoundView> out = new ArrayList<>(query.list(r -> {
            int every = ((Number) r.get(10)).intValue();
            LocalDate starts = CertificateService.date(r.get(11));
            boolean active = Boolean.TRUE.equals(r.get(12));
            OffsetDateTime last = CertificateService.time(r.get(16));
            LocalDate lastDay = last == null ? null : last.atZoneSameInstant(ZONE).toLocalDate();
            LocalDate due = EnergyRules.nextDue(starts, every, lastDay);
            String code = r.getString(6);
            return new RoundView((UUID) r.get(0), r.getString(1), (UUID) r.get(2), r.getString(3), (UUID) r.get(4), (UUID) r.get(5),
                    code == null || code.isEmpty() ? null : code, r.getString(7), (UUID) r.get(8), r.getString(9), every, starts, active, due,
                    EnergyRules.roundState(active, due, every, today), (UUID) r.get(15), last,
                    r.get(17) == null ? null : Inspection.Result.valueOf(r.getString(17)), ((Number) r.get(18)).intValue(), r.getString(13),
                    ((Number) r.get(14)).longValue());
        }));
        out.sort(Comparator.comparing((RoundView r) -> r.state() == EnergyRules.RoundState.PAUSED).thenComparing(RoundView::nextDue)
                .thenComparing(RoundView::name));
        return out;
    }

    private RoundView roundView(UUID id) {
        return roundRows(null, null, null, id).getFirst();
    }

    private static final String ACTION_SELECT = """
            SELECT x.id, x.number, b.id, b.name, x.asset_id, x.location_id, a.code, coalesce(a.name, l.name), x.inspection_id, i.number,
                   x.item_key, x.title, x.severity, x.owner_membership_id, x.owner_name, x.due_on, x.status, x.closed_at, x.closed_note, x.note,
                   x.created_at, x.version
            FROM hse_action x LEFT JOIN asset a ON a.id = x.asset_id LEFT JOIN location l ON l.id = x.location_id
            JOIN branch b ON b.id = coalesce(a.branch_id, x.branch_id) LEFT JOIN inspection i ON i.id = x.inspection_id""";

    private List<ActionView> actionRows(EnergyRules.Severity severity, UUID assetId, UUID locationId, UUID inspectionId, String q, UUID branchId,
                                        String sector, UUID only) {
        Map<String, Object> p = new HashMap<>();
        String where = only == null ? scope.scopeOn("coalesce(a.branch_id, x.branch_id)", "a.sector_code", true, branchId, sector, p) : " AND x.id = :only";
        String like = q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(Locale.ROOT) + "%";
        var query = cs.sql(ACTION_SELECT + " WHERE x.organisation_id = :org AND x.deleted_at IS NULL" + where
                + (severity == null ? "" : " AND x.severity = :severity")
                + (assetId == null ? "" : " AND x.asset_id = :asset")
                + (locationId == null ? "" : " AND x.location_id = :location")
                + (inspectionId == null ? "" : " AND x.inspection_id = :inspection")
                + (like == null ? "" : " AND (lower(x.number) LIKE :q OR lower(x.title) LIKE :q OR lower(coalesce(x.owner_name, '')) LIKE :q)")
                + " ORDER BY (x.status = 'OPEN') DESC, x.due_on NULLS LAST, x.number LIMIT " + MAX_ROWS).param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (only != null) query.param("only", only);
        if (severity != null) query.param("severity", severity.name());
        if (assetId != null) query.param("asset", assetId);
        if (locationId != null) query.param("location", locationId);
        if (inspectionId != null) query.param("inspection", inspectionId);
        if (like != null) query.param("q", like);
        LocalDate today = AppTime.today();
        return query.list(r -> {
            LocalDate due = CertificateService.date(r.get(15));
            String status = r.getString(16);
            return new ActionView((UUID) r.get(0), r.getString(1), (UUID) r.get(2), r.getString(3), (UUID) r.get(4), (UUID) r.get(5), r.getString(6),
                    r.getString(7), (UUID) r.get(8), r.getString(9), r.getString(10), r.getString(11), EnergyRules.Severity.valueOf(r.getString(12)),
                    (UUID) r.get(13), r.getString(14), due, HseAction.Status.valueOf(status), EnergyRules.actionState(status, due, today),
                    CertificateService.time(r.get(17)), r.getString(18), r.getString(19), CertificateService.time(r.get(20)),
                    ((Number) r.get(21)).longValue());
        });
    }

    private ActionView actionView(UUID id) {
        return actionRows(null, null, null, null, null, null, null, id).getFirst();
    }

    private HseAction newAction(UUID branch, UUID asset, UUID location, UUID inspection, String itemKey, String title, EnergyRules.Severity severity,
                                UUID owner, String ownerName, LocalDate dueOn, String note) {
        EnergyRules.Severity s = severity == null ? EnergyRules.Severity.MEDIUM : severity;
        String name = EnergyRules.text(ownerName, 120);
        if (owner != null) {
            String member = memberName(owner);
            if (name == null) name = member;
        }
        HseAction a = new HseAction();
        a.setId(JavaUtils.genId());
        a.setOrganisationId(CurrentUser.organisationId());
        int year = AppTime.now().atZoneSameInstant(ZONE).getYear();
        a.setNumber(EnergyRules.actionNumber(year, counters.next(CurrentUser.organisationId(), COUNTER + "-" + year)));
        a.setBranchId(branch);
        a.setAssetId(asset);
        a.setLocationId(location);
        a.setInspectionId(inspection);
        a.setItemKey(itemKey);
        a.setTitle(title);
        a.setSeverity(HseAction.Severity.valueOf(s.name()));
        a.setOwnerMembershipId(owner);
        a.setOwnerName(name);
        a.setDueOn(dueOn != null ? dueOn : AppTime.today().plusDays(EnergyRules.daysToFix(s)));
        a.setStatus(HseAction.Status.OPEN);
        a.setNote(note);
        cs.save(a);
        cs.flush();
        return a;
    }

    private InspectionService.TemplateView requireTemplate(UUID id) {
        InspectionService.TemplateView t = inspections.template(id);
        if (!KIND.equals(t.kind())) throw new ApiError(HttpStatus.BAD_REQUEST, t.name() + " is not an HSE checklist.", "TEMPLATE_NOT_HSE");
        if (!t.active()) throw new ApiError(HttpStatus.BAD_REQUEST, t.name() + " is no longer in use.", "TEMPLATE_INACTIVE");
        return t;
    }

    private static int interval(Integer every) {
        if (every == null || every < 1 || every > 366) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give how often, 1 to 366 days.", "INTERVAL_INVALID");
        }
        return every;
    }

    /** The member's name (their email when they have none); 404 {@code MEMBER_NOT_FOUND}. */
    private String memberName(UUID membershipId) {
        List<String> names = cs.sql("SELECT coalesce(nullif(btrim(u.full_name), ''), u.email::text) FROM membership m JOIN app_user u ON u.id = m.user_id"
                + " WHERE m.id = :id AND m.deleted_at IS NULL").param("id", membershipId).list(r -> r.getString(0));
        if (names.isEmpty()) throw new ApiError(HttpStatus.NOT_FOUND, "Member not found", "MEMBER_NOT_FOUND");
        String name = names.getFirst();
        return name == null ? null : name.length() > 120 ? name.substring(0, 120) : name;
    }

    /** The round, its branch (and asset) in reach; 404 {@code ROUND_NOT_FOUND} otherwise. */
    private HseRound roundEntity(UUID id) {
        HseRound r = cs.findById(HseRound.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (r == null || !reachable(r.getBranchId(), r.getAssetId())) throw new ApiError(HttpStatus.NOT_FOUND, "Round not found", "ROUND_NOT_FOUND");
        return r;
    }

    /** The action, its branch (and asset) in reach; 404 {@code ACTION_NOT_FOUND} otherwise. */
    private HseAction actionEntity(UUID id) {
        HseAction a = cs.findById(HseAction.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (a == null || !reachable(a.getBranchId(), a.getAssetId())) throw new ApiError(HttpStatus.NOT_FOUND, "Action not found", "ACTION_NOT_FOUND");
        return a;
    }

    private boolean reachable(UUID branch, UUID asset) {
        if (asset != null) {
            try {
                ledger.reachable(asset);
                return true;
            } catch (ApiError e) {
                return false;
            }
        }
        return scope.reaches(branch, null);
    }

    private void lock(com.pointregister.entities.BaseModel e, long version) {
        cs.getEm().refresh(e, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (version != e.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
