package com.pointregister.maintenance.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.access.application.SectorScope;
import com.pointregister.approval.application.ApprovalRules;
import com.pointregister.approval.application.ApprovalService;
import com.pointregister.approval.domain.ApprovalRule;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.factory.SyncCursor;
import com.pointregister.maintenance.domain.*;
import com.pointregister.media.application.MediaService;
import com.pointregister.movement.application.MovementService;
import com.pointregister.movement.application.ThirdPartyService;
import com.pointregister.movement.domain.Movement;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import com.pointregister.utils.RequestContext;
import jakarta.persistence.LockModeType;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Work orders: the lifecycle from creation to closing (the spec's table), approval through the Phase 3 levels above a
 * value, assignment to a technician or a vendor (an off-site repair opens a Phase 3 movement "With third party"),
 * service-level times, taking the asset out of service (UNDER_REPAIR, downtime) and back, the checklist, and the
 * ledger events of the work. Costs, labour and parts are added by the cost side of the module.
 * <p>
 * A work order belongs to its asset's branch and sector: members see those they reach (404 otherwise); a Technician
 * sees only those assigned to them.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class WorkOrderService {
    static final String COUNTER = "work_order_number";
    static final String HOLD_KIND = "WORK_ORDER";
    static final String MEDIA_TARGET = "work_order";
    static final String TECHNICIAN = "TECHNICIAN";
    /** The hold reason of work waiting for its extra cost to be approved. */
    public static final String EXTRA_COST_HOLD = "Waiting for approval of the extra cost.";
    /** The hold reason after the extra cost was rejected: the work resumes once the costs are back within the approval. */
    public static final String EXTRA_COST_REJECTED_HOLD = "The extra cost was rejected.";
    private static final int MAX_TASKS = 100;

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final AssetLedger ledger;
    private final ApprovalService approvals;
    private final OrgCounters counters;
    private final MaintenanceSettingsService settings;
    private final ThirdPartyService thirdParties;
    private final MovementService movements;
    private final MediaService media;
    private final ObjectProvider<com.pointregister.finance.application.ValueAdjustmentService> finance;
    private final ObjectProvider<ContractCover> contracts;
    private final List<WorkOrderListener> listeners;

    public WorkOrderService(CrudService cs, AccessService access, BranchService branches, AssetLedger ledger, ApprovalService approvals,
                            OrgCounters counters, MaintenanceSettingsService settings, ThirdPartyService thirdParties,
                            MovementService movements, MediaService media, ObjectProvider<ContractCover> contracts,
                            ObjectProvider<com.pointregister.finance.application.ValueAdjustmentService> finance,
                            List<WorkOrderListener> listeners) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.ledger = ledger;
        this.approvals = approvals;
        this.counters = counters;
        this.settings = settings;
        this.thirdParties = thirdParties;
        this.movements = movements;
        this.media = media;
        this.finance = finance;
        this.contracts = contracts;
        this.listeners = List.copyOf(listeners);
    }

    // ---- requests and views

    public record NewWorkOrder(UUID assetId, WorkOrder.Type type, WorkOrder.Priority priority, String title, String description,
                               Boolean outOfService, BigDecimal estimatedCost, String currency) {
    }

    /** Only the values sent change; {@code version} is the one read. */
    public record WorkOrderChange(Long version, String title, String description, WorkOrder.Priority priority, BigDecimal estimatedCost,
                                  Boolean outOfService, Boolean isImprovement) {
    }

    /** A note with the version read (start, resume, close, approve ...). */
    public record Step(Long version, String note) {
    }

    /** To a member (assigneeMembershipId) or a vendor (vendorId, optionally under a contract, off-site or not). */
    public record Assignment(Long version, UUID assigneeMembershipId, UUID vendorId, UUID contractId, Boolean offsite,
                             LocalDate expectedBackOn, String note) {
    }

    public record Hold(Long version, String reason) {
    }

    /**
     * Completing: the condition after the work (required), whether it could not be fixed, the meter reading at the
     * service, a note; {@code doneOnSite} for an off-site work order whose asset never left; {@code returnToService}
     * false keeps the asset out of service.
     */
    public record Completion(Long version, Asset.Condition conditionAfter, Boolean beyondRepair, BigDecimal meterReading, String note,
                             Boolean isImprovement, Boolean doneOnSite, Boolean returnToService) {
    }

    public record Cancellation(Long version, String reason) {
    }

    public record TaskResult(UUID taskId, WorkOrderTask.Result result, BigDecimal value, String note) {
    }

    public record TaskResults(Long version, List<TaskResult> tasks) {
    }

    public record TaskView(UUID id, int seq, String text, MaintenancePlanTask.Kind kind, String unit, boolean failRaisesCorrective,
                           WorkOrderTask.Result result, BigDecimal value, String note) {
    }

    public record StepView(UUID id, String step, String fromStatus, String toStatus, String note, JsonNode data, String actorName,
                           OffsetDateTime occurredAt) {
    }

    public record DowntimeView(UUID id, Downtime.Cause cause, String reason, OffsetDateTime startedAt, OffsetDateTime endedAt,
                               BigDecimal hours, UUID workOrderId) {
    }

    public record WorkOrderView(UUID id, String number, WorkOrder.Type type, WorkOrder.Priority priority, WorkOrder.Status status,
                                UUID assetId, String assetCode, String assetName, UUID branchId, String sectorCode, UUID planId,
                                UUID faultRequestId, String title, String description, boolean outOfService,
                                UUID assigneeMembershipId, String assigneeName, UUID vendorId, UUID contractId, boolean offsite,
                                UUID movementId, BigDecimal estimatedCost, BigDecimal approvedAmount, String currency,
                                LocalDate dueDate, BigDecimal dueMeter, OffsetDateTime assignedAt, OffsetDateTime responseDueAt,
                                OffsetDateTime completionDueAt, OffsetDateTime startedAt, OffsetDateTime completedAt,
                                OffsetDateTime closedAt, String conditionAfter, boolean beyondRepair, boolean isImprovement,
                                BigDecimal meterAtCompletion, String completionNote, Boolean slaResponseMet,
                                Boolean slaResolutionMet, boolean overdue, String holdReason, String cancelReason,
                                OffsetDateTime createdAt, long version) {
    }

    /** The work order with its checklist, timeline, approval steps and downtime. */
    public record WorkOrderDetail(WorkOrderView workOrder, List<TaskView> tasks, List<StepView> steps,
                                  ApprovalService.State approval, List<DowntimeView> downtime) {
    }

    /** List filters; null for any. {@code mine}: assigned to the caller. {@code overdue}: open past its completion time. */
    public record Filter(WorkOrder.Status status, WorkOrder.Type type, WorkOrder.Priority priority, UUID assigneeMembershipId,
                         UUID vendorId, UUID assetId, Boolean overdue, UUID branchId, String sector, Boolean mine, Boolean open) {
    }

    // ---- reading

    /** {@code GET /work-orders}: newest first, in reach (a Technician: assigned to them). */
    public PagedResult<WorkOrderView> list(Filter f, Pageable pageable) {
        return list(f, pageable, null);
    }

    /**
     * As above; with a {@code window} ({@code ?updatedSince=}) the same filters and reach, but the work orders changed at
     * or after its time, ordered by (change time, id) and paged by cursor ({@link Pagination#nativeSync}), of at most
     * {@code pageable}'s size. Closed and cancelled ones are listed as always; soft-deleted rows stay out.
     */
    public PagedResult<WorkOrderView> list(Filter f, Pageable pageable, SyncCursor.Window window) {
        Filter in = f == null ? new Filter(null, null, null, null, null, null, null, null, null, null, null) : f;
        StringBuilder sql = new StringBuilder(window == null ? "SELECT w.id FROM work_order w WHERE w.deleted_at IS NULL"
                : "SELECT w.id, " + SyncCursor.sqlTime("w") + " AS sync_at FROM work_order w WHERE w.deleted_at IS NULL");
        Map<String, Object> p = new HashMap<>();
        BranchScope scope = access.scope();
        if (!scope.all()) {
            List<UUID> reach = branches.reachableIds(scope);
            sql.append(" AND w.branch_id IN (:reach)");
            p.put("reach", reach.isEmpty() ? List.of(new UUID(0, 0)) : reach);
        }
        SectorScope sectors = access.sectorScope();
        String sector = in.sector() == null || in.sector().isBlank() ? null : in.sector().strip().toUpperCase(Locale.ROOT);
        if (sector != null) access.requireSector(sector);
        if (sector != null) {
            sql.append(" AND w.sector_code = :sector");
            p.put("sector", sector);
        } else if (!sectors.all()) {
            List<String> codes = sectors.filter(sectors.codes());
            sql.append(" AND w.sector_code IN (:sectors)");
            p.put("sectors", codes.isEmpty() ? List.of("") : codes);
        }
        if (technician() || Boolean.TRUE.equals(in.mine())) {
            sql.append(" AND w.assignee_membership_id = :me");
            p.put("me", CurrentUser.membershipId());
        }
        if (in.branchId() != null) {
            sql.append(" AND w.branch_id IN (SELECT b.id FROM branch b WHERE b.organisation_id = :org AND b.path <@ CAST(:path AS ltree))");
            p.put("org", CurrentUser.organisationId());
            p.put("path", branches.getReachable(in.branchId()).getPath());
        }
        if (in.status() != null) {
            sql.append(" AND w.status = :status");
            p.put("status", in.status().name());
        }
        if (Boolean.TRUE.equals(in.open())) sql.append(" AND w.status IN ('OPEN', 'PENDING_APPROVAL', 'ASSIGNED', 'IN_PROGRESS', 'ON_HOLD')");
        if (in.type() != null) {
            sql.append(" AND w.type = :type");
            p.put("type", in.type().name());
        }
        if (in.priority() != null) {
            sql.append(" AND w.priority = :priority");
            p.put("priority", in.priority().name());
        }
        if (in.assigneeMembershipId() != null) {
            sql.append(" AND w.assignee_membership_id = :assignee");
            p.put("assignee", in.assigneeMembershipId());
        }
        if (in.vendorId() != null) {
            sql.append(" AND w.vendor_id = :vendor");
            p.put("vendor", in.vendorId());
        }
        if (in.assetId() != null) {
            sql.append(" AND w.asset_id = :asset");
            p.put("asset", in.assetId());
        }
        if (Boolean.TRUE.equals(in.overdue())) {
            sql.append(" AND w.status IN ('OPEN', 'PENDING_APPROVAL', 'ASSIGNED', 'IN_PROGRESS', 'ON_HOLD')"
                    + " AND w.completion_due_at < :now");
            p.put("now", AppTime.now());
        }
        PagedResult<UUID> ids;
        if (window != null) {
            sql.append(window.sqlCondition("w")).append(SyncCursor.Window.sqlOrder("w"));
            p.putAll(window.params());
            PagedResult<SyncCursor> keys = Pagination.nativeSync(cs.sql(sql.toString()).params(p), pageable.getPageSize(),
                    r -> SyncCursor.of(r.getOffsetDateTime("sync_at"), (UUID) r.get("id")), k -> k);
            ids = Pagination.withContent(keys, keys.pageResult().stream().map(SyncCursor::id).toList());
        } else {
            sql.append(" ORDER BY w.created_at DESC, w.id");
            ids = Pagination.nativePage(cs.sql(sql.toString()).params(p), pageable, r -> (UUID) r.get(0));
        }
        Map<UUID, WorkOrder> byId = new HashMap<>();
        if (!ids.pageResult().isEmpty()) {
            WorkOrder.query(cs.getEm()).whereIn(WorkOrder._id, ids.pageResult()).list().forEach(w -> byId.put(w.getId(), w));
        }
        List<WorkOrder> page = ids.pageResult().stream().map(byId::get).filter(Objects::nonNull).toList();
        return Pagination.withContent(ids, views(page));
    }

    /** {@code GET /work-orders/{id}}. 404 {@code WORK_ORDER_NOT_FOUND}. */
    public WorkOrderDetail get(UUID id) {
        return detail(visible(id));
    }

    /** {@code GET /work-orders/{id}/steps}: the timeline, oldest first. */
    public List<StepView> steps(UUID id) {
        return steps(visible(id));
    }

    // ---- creating

    /**
     * {@code POST /work-orders}: a corrective, inspection, calibration or emergency work order on an asset in reach (a
     * preventive one comes from a plan). Out of service: the asset is UNDER_REPAIR and downtime starts now. 400
     * {@code TYPE_REQUIRED}, {@code TYPE_FROM_PLAN}, {@code TITLE_REQUIRED}, {@code AMOUNT_INVALID}; 404
     * {@code ASSET_NOT_FOUND}; 409 {@code ASSET_DISPOSED}.
     */
    @Transactional
    public WorkOrderDetail create(NewWorkOrder in) {
        if (in.type() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the type of work.", "TYPE_REQUIRED");
        if (in.type() == WorkOrder.Type.PREVENTIVE) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Preventive work orders come from maintenance plans.", "TYPE_FROM_PLAN");
        }
        AssetLedger.AssetRef a = ledger.reachable(in.assetId());
        requireOnRegister(a);
        WorkOrder w = newWorkOrder(CurrentUser.organisationId(), a, in.type(), in.priority(), title(in.title()),
                MaintenanceRules.note(in.description(), 4000), CurrentUser.membershipId());
        w.setEstimatedCost(MaintenanceRules.money(in.estimatedCost()));
        if (in.currency() != null) w.setCurrency(currency(in.currency()));
        cs.save(w);
        cs.flush();
        step(w, "CREATED", null, w.getStatus(), null, Map.of());
        if (Boolean.TRUE.equals(in.outOfService())) takeOutOfService(w, cause(w.getType()), null);
        return detail(w);
    }

    /**
     * A work order made by the system (the scheduler, a fault converted, a failed checklist task): no reach check, no
     * signed-in person needed. The caller has checked the asset is on the register.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public WorkOrder open(UUID organisationId, AssetLedger.AssetRef asset, WorkOrder.Type type, WorkOrder.Priority priority, String title,
                          String description, UUID createdBy) {
        WorkOrder w = newWorkOrder(organisationId, asset, type, priority, title, description, createdBy);
        cs.save(w);
        cs.flush();
        step(w, "CREATED", null, w.getStatus(), null, Map.of());
        return w;
    }

    private WorkOrder newWorkOrder(UUID org, AssetLedger.AssetRef a, WorkOrder.Type type, WorkOrder.Priority priority, String title,
                                   String description, UUID createdBy) {
        WorkOrder w = new WorkOrder();
        w.setId(JavaUtils.genId());
        w.setOrganisationId(org);
        w.setNumber(MaintenanceRules.number(AppTime.today().getYear(), counters.next(org, COUNTER)));
        w.setType(type);
        w.setPriority(priority == null ? (type == WorkOrder.Type.EMERGENCY ? WorkOrder.Priority.CRITICAL : WorkOrder.Priority.NORMAL) : priority);
        w.setAssetId(a.id());
        w.setBranchId(a.branchId());
        w.setSectorCode(a.sectorCode());
        w.setTitle(title);
        w.setDescription(description);
        w.setCurrency(a.currency() != null ? a.currency() : "GHS");
        w.setCreatedByMembershipId(createdBy);
        return w;
    }

    /** Copies a plan's checklist into the work order. */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void copyTasks(WorkOrder w, List<MaintenancePlanTask> tasks) {
        for (MaintenancePlanTask t : tasks) {
            WorkOrderTask x = new WorkOrderTask();
            x.setId(JavaUtils.genId());
            x.setOrganisationId(w.getOrganisationId());
            x.setWorkOrderId(w.getId());
            x.setSeq(t.getSeq());
            x.setText(t.getText());
            x.setKind(t.getKind());
            x.setUnit(t.getUnit());
            x.setFailRaisesCorrective(t.isFailRaisesCorrective());
            cs.save(x);
        }
        cs.flush();
    }

    // ---- changing

    /**
     * {@code PATCH /work-orders/{id}}: title, description, priority and estimate while not started (the estimate not
     * while approval is under way); out of service while open; the improvement flag until closed. 409
     * {@code WORK_ORDER_WRONG_STATUS}, {@code VERSION_CONFLICT}.
     */
    @Transactional
    public WorkOrderDetail update(UUID id, WorkOrderChange in) {
        WorkOrder w = writable(id, in.version());
        boolean reapprove = false;
        boolean notStarted = EnumSet.of(WorkOrder.Status.OPEN, WorkOrder.Status.ASSIGNED, WorkOrder.Status.PENDING_APPROVAL)
                .contains(w.getStatus());
        if (in.title() != null || in.description() != null || in.priority() != null || in.estimatedCost() != null) {
            if (!notStarted) throw wrongStatus(w, "Details change only before the work starts.");
        }
        if (in.title() != null) w.setTitle(title(in.title()));
        if (in.description() != null) w.setDescription(MaintenanceRules.note(in.description(), 4000));
        if (in.priority() != null && in.priority() != w.getPriority()) {
            w.setPriority(in.priority());
            if (w.getAssignedAt() != null) slaTimes(w, w.getAssignedAt());
        }
        if (in.estimatedCost() != null) {
            if (w.getStatus() == WorkOrder.Status.PENDING_APPROVAL) throw wrongStatus(w, "The estimate is being approved.");
            BigDecimal estimate = MaintenanceRules.money(in.estimatedCost());
            w.setEstimatedCost(estimate);
            // a higher estimate than approved is approved again: at once for assigned work, else at the assignment
            if (w.getApprovedAmount() != null && estimate.compareTo(w.getApprovedAmount()) > 0) {
                approvals.cancel(ApprovalRule.Subject.WORK_ORDER, w.getId());
                w.setApprovedAmount(null);
                reapprove = w.getStatus() == WorkOrder.Status.ASSIGNED && w.getType() != WorkOrder.Type.EMERGENCY;
            }
        }
        if (in.isImprovement() != null) {
            if (w.getStatus() == WorkOrder.Status.CLOSED) throw wrongStatus(w, "A closed work order is locked.");
            w.setIsImprovement(in.isImprovement());
        }
        cs.save(w);
        cs.flush();
        if (in.outOfService() != null && in.outOfService() != w.isOutOfService()) {
            if (!MaintenanceRules.OPEN.contains(w.getStatus())) throw wrongStatus(w, "Only open work takes an asset out of service.");
            if (in.outOfService()) takeOutOfService(w, cause(w.getType()), null);
            else returnToService(w, null);
        }
        step(w, "UPDATED", w.getStatus(), w.getStatus(), null, Map.of());
        if (reapprove) openApproval(w, null);
        return detail(w);
    }

    /**
     * {@code POST /work-orders/{id}/submit-approval}: opens the approval of the estimate through the levels that apply
     * (the work order's type and estimated cost); with none, it is approved at once. An emergency skips approval (it
     * is reviewed afterwards). 409 {@code WORK_ORDER_WRONG_STATUS}, {@code ALREADY_APPROVED}.
     */
    @Transactional
    public WorkOrderDetail submitApproval(UUID id, Step in) {
        WorkOrder w = writable(id, in == null ? null : in.version());
        if (!EnumSet.of(WorkOrder.Status.OPEN, WorkOrder.Status.ASSIGNED).contains(w.getStatus())) {
            throw wrongStatus(w, "Only work not yet started is sent for approval.");
        }
        if (w.getApprovedAmount() != null) throw new ApiError(HttpStatus.CONFLICT, "This work order is already approved.", "ALREADY_APPROVED");
        if (w.getType() == WorkOrder.Type.EMERGENCY) {
            throw new ApiError(HttpStatus.CONFLICT, "Emergency work skips approval; it is reviewed afterwards.", "NO_APPROVAL_NEEDED");
        }
        openApproval(w, in == null ? null : in.note());
        return detail(w);
    }

    /**
     * {@code POST /work-orders/{id}/approve} and {@code /reject} (WORK_ORDER_APPROVE): decides the lowest pending
     * level. The last approval sends the work order on (ASSIGNED when it has an assignee, else OPEN); a rejection ends it
     * (the asset goes back into service). 409 {@code NOTHING_TO_APPROVE}, {@code SELF_APPROVAL}; 403
     * {@code APPROVER_ROLE_REQUIRED}; 400 {@code NOTE_REQUIRED} (a rejection says why).
     */
    @Transactional
    public WorkOrderDetail decide(UUID id, Step in, boolean approve) {
        WorkOrder w = writable(id, in == null ? null : in.version());
        boolean extraCost = (w.getStatus() == WorkOrder.Status.ON_HOLD && EXTRA_COST_HOLD.equals(w.getHoldReason()))
                || (w.getStatus() == WorkOrder.Status.COMPLETED && approvalState(w).outcome() == ApprovalRules.Outcome.PENDING);
        if (w.getStatus() != WorkOrder.Status.PENDING_APPROVAL && !extraCost) throw wrongStatus(w, "Nothing is waiting for approval.");
        ApprovalService.State state = approvals.decide(ApprovalRule.Subject.WORK_ORDER, w.getId(), approve, in == null ? null : in.note(),
                List.of(w.getBranchId()), List.of(w.getSectorCode()));
        if (extraCost) {
            extraCostDecided(w, state, in == null ? null : in.note());
            return detail(w);
        }
        if (state.outcome() == ApprovalRules.Outcome.REJECTED) {
            WorkOrder.Status from = w.getStatus();
            w.setStatus(WorkOrder.Status.REJECTED);
            w.setCancelReason(MaintenanceRules.note(in == null ? null : in.note(), 1000));
            w.setClosedAt(AppTime.now());
            cs.save(w);
            cs.flush();
            if (w.isOutOfService()) returnToService(w, null);
            if (w.getMovementId() != null && EnumSet.of(Movement.Status.REQUESTED, Movement.Status.APPROVED)
                    .contains(movements.get(w.getMovementId()).movement().status())) {
                cancelMovement(w, "The work order was rejected.");
            }
            step(w, "REJECTED", from, w.getStatus(), w.getCancelReason(), Map.of());
        } else if (state.outcome() == ApprovalRules.Outcome.APPROVED) {
            approved(w);
        } else {
            step(w, "APPROVAL_STEP", w.getStatus(), w.getStatus(), MaintenanceRules.note(in == null ? null : in.note(), 1000), Map.of());
        }
        return detail(w);
    }

    /**
     * {@code POST /work-orders/{id}/assign} (WORK_ORDER_ASSIGN): to a member who may execute work orders and reaches the
     * asset (400 {@code ASSIGNEE_INVALID}), or to a vendor (a Phase 3 third party; 404 {@code THIRD_PARTY_NOT_FOUND}),
     * optionally under a service contract; off-site with a vendor opens a movement "With third party" for the asset.
     * The service-level clock starts. When approval levels apply and the estimate is not approved yet, it waits in
     * PENDING_APPROVAL first (an emergency never waits). 400 {@code ASSIGNEE_REQUIRED}, {@code OFFSITE_NEEDS_VENDOR}; 409
     * {@code WORK_ORDER_WRONG_STATUS}.
     */
    @Transactional
    public WorkOrderDetail assign(UUID id, Assignment in) {
        WorkOrder w = writable(id, in.version());
        if (!EnumSet.of(WorkOrder.Status.OPEN, WorkOrder.Status.ASSIGNED).contains(w.getStatus())) {
            throw wrongStatus(w, "Only work not yet started is assigned.");
        }
        if (in.assigneeMembershipId() == null && in.vendorId() == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose a technician or a vendor.", "ASSIGNEE_REQUIRED");
        }
        boolean offsite = Boolean.TRUE.equals(in.offsite());
        if (offsite && in.vendorId() == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "An off-site repair is at a vendor: choose the vendor.", "OFFSITE_NEEDS_VENDOR");
        }
        if (in.assigneeMembershipId() != null) requireAssignee(w, in.assigneeMembershipId());
        if (in.vendorId() != null) requireVendor(in.vendorId());
        // the contract: the one named (it must be the vendor's), else the one covering the asset for this vendor
        UUID contractId = null;
        ContractCover cc = contracts.getIfAvailable();
        if (in.contractId() != null) {
            ContractCover.Cover c = cc == null ? null : cc.cover(in.contractId()).orElse(null);
            if (c == null) throw new ApiError(HttpStatus.NOT_FOUND, "Service contract not found", "CONTRACT_NOT_FOUND");
            if (in.vendorId() == null || !c.vendorId().equals(in.vendorId())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "The contract is not the vendor's.", "CONTRACT_VENDOR_MISMATCH");
            }
            contractId = c.contractId();
        } else if (in.vendorId() != null && cc != null) {
            contractId = cc.coverFor(w.getAssetId(), in.vendorId()).map(ContractCover.Cover::contractId).orElse(null);
        }
        if (w.isOffsite() && w.getMovementId() != null && (!offsite || !Objects.equals(in.vendorId(), w.getVendorId()))) {
            throw new ApiError(HttpStatus.CONFLICT, "The asset is already on its way to the vendor: finish or cancel that movement first.",
                    "MOVEMENT_OPEN");
        }
        w.setAssigneeMembershipId(in.assigneeMembershipId());
        w.setVendorId(in.vendorId());
        w.setContractId(contractId);
        w.setOffsite(offsite);
        cs.save(w);
        cs.flush();
        step(w, "ASSIGNMENT", w.getStatus(), w.getStatus(), MaintenanceRules.note(in.note(), 1000), assignmentData(w));
        if (offsite && w.getMovementId() == null) openMovement(w, in.expectedBackOn());
        if (w.getType() != WorkOrder.Type.EMERGENCY && w.getApprovedAmount() == null) {
            if (!openApproval(w, null)) return detail(w);
        } else {
            toAssigned(w);
        }
        return detail(w);
    }

    /** {@code POST /work-orders/{id}/start} (WORK_ORDER_EXECUTE): work started (Repair started); the response time is met or not. */
    @Transactional
    public WorkOrderDetail start(UUID id, Step in) {
        WorkOrder w = writable(id, in == null ? null : in.version());
        requireExecutor(w);
        MaintenanceRules.requireMove(w.getStatus(), WorkOrder.Status.IN_PROGRESS);
        if (w.getStatus() != WorkOrder.Status.ASSIGNED) throw wrongStatus(w, "Start assigned work.");
        if (w.getType() != WorkOrder.Type.EMERGENCY && w.getApprovedAmount() == null) {
            throw new ApiError(HttpStatus.CONFLICT, "The estimate is not approved yet.", "APPROVAL_REQUIRED");
        }
        WorkOrder.Status from = w.getStatus();
        OffsetDateTime now = AppTime.now();
        w.setStatus(WorkOrder.Status.IN_PROGRESS);
        w.setStartedAt(now);
        w.setSlaResponseMet(MaintenanceRules.met(w.getResponseDueAt(), now));
        cs.save(w);
        cs.flush();
        ledger.record(w.getAssetId(), AssetEventType.REPAIR_STARTED, eventData(w));
        step(w, "STARTED", from, w.getStatus(), MaintenanceRules.note(in == null ? null : in.note(), 1000), Map.of());
        return detail(w);
    }

    /** {@code POST /work-orders/{id}/hold}: waiting for parts, the vendor, access or extra approval (400 {@code REASON_REQUIRED}). */
    @Transactional
    public WorkOrderDetail hold(UUID id, Hold in) {
        WorkOrder w = writable(id, in.version());
        requireExecutor(w);
        MaintenanceRules.requireMove(w.getStatus(), WorkOrder.Status.ON_HOLD);
        String reason = MaintenanceRules.note(in.reason(), 1000);
        if (reason == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say what the work is waiting for.", "REASON_REQUIRED");
        WorkOrder.Status from = w.getStatus();
        w.setStatus(WorkOrder.Status.ON_HOLD);
        w.setHoldReason(reason);
        cs.save(w);
        cs.flush();
        step(w, "ON_HOLD", from, w.getStatus(), reason, Map.of());
        return detail(w);
    }

    /** {@code POST /work-orders/{id}/resume}. */
    @Transactional
    public WorkOrderDetail resume(UUID id, Step in) {
        WorkOrder w = writable(id, in == null ? null : in.version());
        requireExecutor(w);
        if (w.getStatus() != WorkOrder.Status.ON_HOLD) throw wrongStatus(w, "Only work on hold is resumed.");
        if (EXTRA_COST_HOLD.equals(w.getHoldReason()) || EXTRA_COST_REJECTED_HOLD.equals(w.getHoldReason())) {
            throw new ApiError(HttpStatus.CONFLICT, "The extra cost must be approved, or taken out of the costs, first.", "APPROVAL_REQUIRED");
        }
        w.setStatus(WorkOrder.Status.IN_PROGRESS);
        w.setHoldReason(null);
        cs.save(w);
        cs.flush();
        step(w, "RESUMED", WorkOrder.Status.ON_HOLD, w.getStatus(), MaintenanceRules.note(in == null ? null : in.note(), 1000), Map.of());
        return detail(w);
    }

    /** {@code PUT /work-orders/{id}/tasks}: checklist results while the work is under way. 400 {@code TASK_UNKNOWN}, {@code VALUE_REQUIRED}. */
    @Transactional
    public WorkOrderDetail tasks(UUID id, TaskResults in) {
        WorkOrder w = writable(id, in.version());
        requireExecutor(w);
        if (!EnumSet.of(WorkOrder.Status.IN_PROGRESS, WorkOrder.Status.ON_HOLD).contains(w.getStatus())) {
            throw wrongStatus(w, "Checklist results are recorded while the work is under way.");
        }
        Map<UUID, WorkOrderTask> byId = new HashMap<>();
        tasksOf(w.getId()).forEach(t -> byId.put(t.getId(), t));
        List<TaskResult> list = in.tasks() == null ? List.of() : in.tasks();
        for (TaskResult r : list) {
            WorkOrderTask t = r.taskId() == null ? null : byId.get(r.taskId());
            if (t == null) throw new ApiError(HttpStatus.BAD_REQUEST, "A task is not one of this work order's.", "TASK_UNKNOWN");
            if (r.value() != null && (r.value().scale() > 3 || r.value().precision() - r.value().scale() > 11)) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "A value has at most 11 digits and 3 decimals.", "VALUE_INVALID");
            }
            if (t.getKind() == MaintenancePlanTask.Kind.VALUE && r.result() != null && r.result() != WorkOrderTask.Result.NA && r.value() == null) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Enter the value measured for: " + t.getText(), "VALUE_REQUIRED");
            }
        }
        for (TaskResult r : list) {
            WorkOrderTask t = byId.get(r.taskId());
            t.setResult(r.result());
            t.setValue(r.value());
            t.setNote(MaintenanceRules.note(r.note(), 1000));
            cs.save(t);
        }
        cs.save(w);
        cs.flush();
        return detail(w);
    }

    /**
     * {@code POST /work-orders/{id}/complete}: the work is done (Repair finished, Service completed, Inspection completed
     * or Calibrated on the asset), with the condition after it. The asset returns to service (its status before) and
     * downtime ends, unless it could not be fixed (beyond repair: it stays out of service, BROKEN, for a disposal). A
     * calibration needs its certificate (a document on the work order); an off-site repair, the asset back from the
     * vendor (or {@code doneOnSite}). A preventive work order moves its plan on. A failed task that raises corrective
     * work opens a corrective work order. 400 {@code CONDITION_REQUIRED}, {@code CERTIFICATE_REQUIRED},
     * {@code TASKS_INCOMPLETE}; 409 {@code ASSET_NOT_BACK}, {@code WORK_ORDER_WRONG_STATUS}.
     */
    @Transactional
    public WorkOrderDetail complete(UUID id, Completion in) {
        WorkOrder w = writable(id, in.version());
        requireExecutor(w);
        MaintenanceRules.requireMove(w.getStatus(), WorkOrder.Status.COMPLETED);
        if (in.conditionAfter() == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Record the asset's condition after the work.", "CONDITION_REQUIRED");
        }
        List<WorkOrderTask> tasks = tasksOf(w.getId());
        if (tasks.stream().anyMatch(t -> t.getResult() == null)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Record a result for every checklist task (n/a where it does not apply).",
                    "TASKS_INCOMPLETE");
        }
        if (w.getType() == WorkOrder.Type.CALIBRATION
                && media.listFor(MEDIA_TARGET, w.getId()).stream().noneMatch(m -> "DOCUMENT".equals(m.kind().name()))) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Attach the calibration certificate first.", "CERTIFICATE_REQUIRED");
        }
        if (w.isOffsite() && w.getMovementId() != null) {
            Movement.Status ms = movements.get(w.getMovementId()).movement().status();
            boolean away = EnumSet.of(Movement.Status.IN_TRANSIT, Movement.Status.WITH_THIRD_PARTY).contains(ms);
            boolean notLeft = EnumSet.of(Movement.Status.REQUESTED, Movement.Status.APPROVED).contains(ms);
            if (away || (notLeft && !Boolean.TRUE.equals(in.doneOnSite()))) {
                throw new ApiError(HttpStatus.CONFLICT, "The asset is not back from the vendor: scan it in first.", "ASSET_NOT_BACK");
            }
            // done on site: the asset never left, so its movement ends here
            if (notLeft) cancelMovement(w, "The work was done on site (" + w.getNumber() + ").");
        }
        boolean beyondRepair = Boolean.TRUE.equals(in.beyondRepair());
        Asset.Condition condition = beyondRepair ? Asset.Condition.BROKEN : in.conditionAfter();
        OffsetDateTime now = AppTime.now();
        WorkOrder.Status from = w.getStatus();
        w.setStatus(WorkOrder.Status.COMPLETED);
        w.setCompletedAt(now);
        w.setConditionAfter(condition.name());
        w.setBeyondRepair(beyondRepair);
        w.setCompletionNote(MaintenanceRules.note(in.note(), 4000));
        if (in.isImprovement() != null) w.setIsImprovement(in.isImprovement());
        if (in.meterReading() != null) {
            MaintenanceRules.requireReading(null, in.meterReading(), false, null);
            w.setMeterAtCompletion(in.meterReading());
        }
        w.setSlaResolutionMet(MaintenanceRules.met(w.getCompletionDueAt(), now));
        if (w.getSlaResponseMet() == null) w.setSlaResponseMet(MaintenanceRules.met(w.getResponseDueAt(), w.getStartedAt()));
        cs.save(w);
        cs.flush();

        Map<String, Object> data = eventData(w);
        data.put("conditionAfter", condition.name());
        if (beyondRepair) data.put("beyondRepair", true);
        if (w.getCompletionNote() != null) data.put("note", w.getCompletionNote());
        boolean backInService = !beyondRepair && !Boolean.FALSE.equals(in.returnToService());
        AssetLedger.Change change = AssetLedger.Change.none().withCondition(condition);
        boolean back = w.isOutOfService() && backInService;
        if (back) {
            change = change.withStatus(priorStatus(w));
            BigDecimal hours = endDowntime(w.getAssetId(), now);
            if (hours != null) data.put("downtimeHours", hours);
        }
        // one event: the work finished, the condition after it and, back in service, the status and the downtime
        ledger.apply(w.getAssetId(), AssetEventType.valueOf(MaintenanceRules.finishedEvent(w.getType())), change, data);
        if (back) {
            w.setOutOfService(false);
            cs.save(w);
            cs.flush();
        }
        step(w, "COMPLETED", from, w.getStatus(), w.getCompletionNote(), Map.of("conditionAfter", condition.name()));
        if (w.getPlanId() != null) planDone(w, now.toLocalDate());
        for (WorkOrderTask t : tasks) {
            if (t.getResult() == WorkOrderTask.Result.FAIL && t.isFailRaisesCorrective()) {
                AssetLedger.AssetRef a = ledger.find(w.getAssetId());
                WorkOrder c = open(w.getOrganisationId(), a, WorkOrder.Type.CORRECTIVE, w.getPriority(), title("Failed check: " + t.getText()),
                        "Raised by " + w.getNumber() + (t.getNote() == null ? "" : ": " + t.getNote()), CurrentUser.membershipId());
                step(w, "CORRECTIVE_RAISED", w.getStatus(), w.getStatus(), null, Map.of("workOrderId", c.getId().toString(),
                        "number", c.getNumber()));
            }
        }
        return detail(w);
    }

    /** {@code POST /work-orders/{id}/reopen}: completed work that was not right goes back to IN_PROGRESS (400 {@code REASON_REQUIRED}). */
    @Transactional
    public WorkOrderDetail reopen(UUID id, Step in) {
        WorkOrder w = writable(id, in == null ? null : in.version());
        if (w.getStatus() != WorkOrder.Status.COMPLETED) throw wrongStatus(w, "Only completed work is reopened.");
        String reason = MaintenanceRules.note(in == null ? null : in.note(), 1000);
        if (reason == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why the work is reopened.", "REASON_REQUIRED");
        w.setStatus(WorkOrder.Status.IN_PROGRESS);
        w.setCompletedAt(null);
        w.setSlaResolutionMet(null);
        cs.save(w);
        cs.flush();
        step(w, "REOPENED", WorkOrder.Status.COMPLETED, w.getStatus(), reason, Map.of());
        return detail(w);
    }

    /** {@code POST /work-orders/{id}/close} (WORK_ORDER_CLOSE): checked by the requester or a supervisor; the costs are locked. */
    @Transactional
    public WorkOrderDetail close(UUID id, Step in) {
        WorkOrder w = writable(id, in == null ? null : in.version());
        MaintenanceRules.requireMove(w.getStatus(), WorkOrder.Status.CLOSED);
        if (approvalState(w).outcome() == ApprovalRules.Outcome.PENDING) {
            throw new ApiError(HttpStatus.CONFLICT, "The extra cost is waiting for approval.", "APPROVAL_PENDING");
        }
        if (w.getType() != WorkOrder.Type.EMERGENCY && w.getApprovedAmount() != null) {
            BigDecimal actual = costTotal(w.getId());
            if (MaintenanceRules.needsReapproval(w.getApprovedAmount(), actual, settings.current(w.getOrganisationId()).getExtraCostTolerance())) {
                throw new ApiError(HttpStatus.CONFLICT, "The costs are above the approval: get the extra approved, or correct the costs.",
                        "EXTRA_COST_NOT_APPROVED");
            }
        }
        w.setStatus(WorkOrder.Status.CLOSED);
        w.setClosedAt(AppTime.now());
        cs.save(w);
        cs.flush();
        step(w, "CLOSED", WorkOrder.Status.COMPLETED, w.getStatus(), MaintenanceRules.note(in == null ? null : in.note(), 1000), Map.of());
        // an improvement adds to the asset's cost (an addition in both books) once its costs are locked
        if (w.isIsImprovement()) {
            BigDecimal total = costTotal(w.getId());
            var f = finance.getIfAvailable();
            if (f != null && total != null && total.signum() > 0) {
                f.capitaliseImprovement(w.getAssetId(), total, AppTime.today(), w.getId(), w.getNumber());
                step(w, "CAPITALISED", w.getStatus(), w.getStatus(), null, Map.of("amount", total));
            }
        }
        return detail(w);
    }

    /**
     * {@code POST /work-orders/{id}/cancel}: work not started ends without work (400 {@code REASON_REQUIRED}); the asset
     * goes back into service and pending approvals are cancelled. 409 {@code MOVEMENT_OPEN} while the asset is with a
     * vendor.
     */
    @Transactional
    public WorkOrderDetail cancel(UUID id, Cancellation in) {
        WorkOrder w = writable(id, in.version());
        MaintenanceRules.requireMove(w.getStatus(), WorkOrder.Status.CANCELLED);
        String reason = MaintenanceRules.note(in.reason(), 1000);
        if (reason == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why the work order is cancelled.", "REASON_REQUIRED");
        if (w.getMovementId() != null) {
            Movement.Status ms = movements.get(w.getMovementId()).movement().status();
            if (EnumSet.of(Movement.Status.IN_TRANSIT, Movement.Status.WITH_THIRD_PARTY).contains(ms)) {
                throw new ApiError(HttpStatus.CONFLICT, "The asset is with the vendor: bring it back first.", "MOVEMENT_OPEN");
            }
            if (EnumSet.of(Movement.Status.REQUESTED, Movement.Status.APPROVED).contains(ms)) cancelMovement(w, reason);
        }
        WorkOrder.Status from = w.getStatus();
        approvals.cancel(ApprovalRule.Subject.WORK_ORDER, w.getId());
        w.setStatus(WorkOrder.Status.CANCELLED);
        w.setCancelReason(reason);
        w.setClosedAt(AppTime.now());
        cs.save(w);
        cs.flush();
        if (w.isOutOfService()) returnToService(w, null);
        step(w, "CANCELLED", from, w.getStatus(), reason, Map.of());
        return detail(w);
    }

    /** Labour and costs recorded on a work order. */
    private BigDecimal costTotal(UUID workOrderId) {
        BigDecimal t = cs.sql("""
                        SELECT coalesce((SELECT sum(amount) FROM work_order_labour WHERE work_order_id = :wo AND deleted_at IS NULL), 0)
                             + coalesce((SELECT sum(amount) FROM work_order_cost WHERE work_order_id = :wo AND deleted_at IS NULL), 0) AS total""")
                .param("wo", workOrderId).scalar(BigDecimal.class);
        return t == null ? BigDecimal.ZERO : t;
    }

    // ---- for the fault, cost and contract side of the module

    /**
     * A work order from a fault request (convert): on the fault's asset, in reach (404 {@code ASSET_NOT_FOUND}), linked
     * to the fault; out of service takes the asset out (downtime the fault started is taken over). In the caller's
     * transaction; the caller marks the fault converted. 400 {@code TYPE_FROM_PLAN}, {@code TITLE_REQUIRED}.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public WorkOrder createFromFault(UUID faultRequestId, UUID assetId, WorkOrder.Type type, WorkOrder.Priority priority, String title,
                                     String description, boolean outOfService, BigDecimal estimatedCost) {
        WorkOrder.Type t = type == null ? WorkOrder.Type.CORRECTIVE : type;
        if (t == WorkOrder.Type.PREVENTIVE) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Preventive work orders come from maintenance plans.", "TYPE_FROM_PLAN");
        }
        AssetLedger.AssetRef a = ledger.reachable(assetId);
        requireOnRegister(a);
        WorkOrder w = newWorkOrder(CurrentUser.organisationId(), a, t, priority, title(title), MaintenanceRules.note(description, 4000),
                CurrentUser.membershipId());
        w.setFaultRequestId(faultRequestId);
        w.setEstimatedCost(MaintenanceRules.money(estimatedCost));
        cs.save(w);
        cs.flush();
        step(w, "CREATED", null, w.getStatus(), null, Map.of("faultRequestId", String.valueOf(faultRequestId)));
        if (outOfService) takeOutOfService(w, cause(w.getType()), null);
        return w;
    }

    /** The work order, in reach and still open (a fault is merged into it); 404, 409 {@code WORK_ORDER_WRONG_STATUS}. */
    public WorkOrder requireOpen(UUID id) {
        WorkOrder w = visible(id);
        if (!MaintenanceRules.OPEN.contains(w.getStatus())) throw wrongStatus(w, "Only open work takes more faults.");
        return w;
    }

    /**
     * The work order locked for a cost write, at the version read: in reach and not ended (CLOSED, CANCELLED,
     * REJECTED: 409 {@code WORK_ORDER_WRONG_STATUS}). The caller records the cost, then calls {@link #costsChanged}.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public WorkOrder lockForCosts(UUID id, Long version) {
        WorkOrder w = writable(id, version);
        if (EnumSet.of(WorkOrder.Status.CLOSED, WorkOrder.Status.CANCELLED, WorkOrder.Status.REJECTED).contains(w.getStatus())) {
            throw wrongStatus(w, "Its costs are locked.");
        }
        return w;
    }

    /**
     * After a cost change: an actual total above the approved amount by more than the tolerance (a setting) goes back
     * through approval for the difference. Work under way waits ON_HOLD for it; approved, the approved amount becomes
     * the actual total and the work resumes. Nothing happens for an emergency, or before anything was approved.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void costsChanged(WorkOrder w, BigDecimal actualTotal) {
        if (w.getType() == WorkOrder.Type.EMERGENCY || w.getApprovedAmount() == null || actualTotal == null) return;
        BigDecimal tolerance = settings.current(w.getOrganisationId()).getExtraCostTolerance();
        if (w.getStatus() == WorkOrder.Status.COMPLETED) {
            completedCostsChanged(w, actualTotal, tolerance);
            return;
        }
        if (!MaintenanceRules.needsReapproval(w.getApprovedAmount(), actualTotal, tolerance)) {
            // the costs are back within the approval: work held for the extra resumes
            if (w.getStatus() == WorkOrder.Status.ON_HOLD
                    && (EXTRA_COST_HOLD.equals(w.getHoldReason()) || EXTRA_COST_REJECTED_HOLD.equals(w.getHoldReason()))) {
                approvals.cancel(ApprovalRule.Subject.WORK_ORDER, w.getId());
                w.setEstimatedCost(w.getApprovedAmount());
                w.setStatus(WorkOrder.Status.IN_PROGRESS);
                w.setHoldReason(null);
                cs.save(w);
                cs.flush();
                step(w, "RESUMED", WorkOrder.Status.ON_HOLD, w.getStatus(), "The costs are within the approval again.", Map.of());
            }
            return;
        }
        if (!EnumSet.of(WorkOrder.Status.IN_PROGRESS, WorkOrder.Status.ON_HOLD).contains(w.getStatus())) return;
        if (EXTRA_COST_HOLD.equals(w.getHoldReason())) return;
        if (w.getStatus() == WorkOrder.Status.ON_HOLD && !EXTRA_COST_REJECTED_HOLD.equals(w.getHoldReason())) {
            // held for another reason (parts, access): the extra is approved alongside, the work stays on hold
            w.setHoldReason(EXTRA_COST_HOLD);
        }
        BigDecimal difference = actualTotal.subtract(w.getApprovedAmount());
        ApprovalService.State state = approvals.reopen(ApprovalRule.Subject.WORK_ORDER, w.getId(), w.getType().name(), difference);
        if (state.outcome() == ApprovalRules.Outcome.APPROVED) {
            w.setApprovedAmount(actualTotal);
            cs.save(w);
            cs.flush();
            return;
        }
        WorkOrder.Status from = w.getStatus();
        w.setEstimatedCost(actualTotal);
        w.setStatus(WorkOrder.Status.ON_HOLD);
        w.setHoldReason(EXTRA_COST_HOLD);
        cs.save(w);
        cs.flush();
        step(w, "EXTRA_COST_APPROVAL", from, w.getStatus(), null, Map.of("approved", w.getApprovedAmount(), "actual", actualTotal,
                "difference", difference));
    }

    /**
     * Costs added after completion (a vendor's invoice, parts issued late): above the approval by more than the
     * tolerance, the difference goes through approval while the work order stays COMPLETED, and it cannot be closed until
     * approved (or the costs come back within it, which cancels the round).
     */
    private void completedCostsChanged(WorkOrder w, BigDecimal actualTotal, BigDecimal tolerance) {
        boolean pending = approvalState(w).outcome() == ApprovalRules.Outcome.PENDING;
        if (!MaintenanceRules.needsReapproval(w.getApprovedAmount(), actualTotal, tolerance)) {
            if (pending) {
                approvals.cancel(ApprovalRule.Subject.WORK_ORDER, w.getId());
                w.setEstimatedCost(w.getApprovedAmount());
                cs.save(w);
                cs.flush();
                step(w, "EXTRA_COST_WITHDRAWN", w.getStatus(), w.getStatus(), "The costs are within the approval again.", Map.of());
            }
            return;
        }
        if (pending && actualTotal.compareTo(w.getEstimatedCost() == null ? BigDecimal.ZERO : w.getEstimatedCost()) == 0) return;
        BigDecimal difference = actualTotal.subtract(w.getApprovedAmount());
        ApprovalService.State state = approvals.reopen(ApprovalRule.Subject.WORK_ORDER, w.getId(), w.getType().name(), difference);
        w.setEstimatedCost(actualTotal);
        if (state.outcome() == ApprovalRules.Outcome.APPROVED) w.setApprovedAmount(actualTotal);
        cs.save(w);
        cs.flush();
        if (state.outcome() != ApprovalRules.Outcome.APPROVED) {
            step(w, "EXTRA_COST_APPROVAL", w.getStatus(), w.getStatus(), null, Map.of("approved", w.getApprovedAmount(), "actual", actualTotal,
                    "difference", difference));
        }
    }

    private void extraCostDecided(WorkOrder w, ApprovalService.State state, String note) {
        if (state.outcome() == ApprovalRules.Outcome.APPROVED && w.getStatus() == WorkOrder.Status.COMPLETED) {
            w.setApprovedAmount(w.getEstimatedCost());
            cs.save(w);
            cs.flush();
            step(w, "EXTRA_COST_APPROVED", w.getStatus(), w.getStatus(), MaintenanceRules.note(note, 1000), Map.of());
        } else if (state.outcome() == ApprovalRules.Outcome.REJECTED && w.getStatus() == WorkOrder.Status.COMPLETED) {
            // it stays COMPLETED and cannot be closed until the costs are back within the approval
            step(w, "EXTRA_COST_REJECTED", w.getStatus(), w.getStatus(), MaintenanceRules.note(note, 1000), Map.of());
        } else if (state.outcome() == ApprovalRules.Outcome.APPROVED) {
            w.setApprovedAmount(w.getEstimatedCost());
            w.setStatus(WorkOrder.Status.IN_PROGRESS);
            w.setHoldReason(null);
            cs.save(w);
            cs.flush();
            step(w, "EXTRA_COST_APPROVED", WorkOrder.Status.ON_HOLD, w.getStatus(), MaintenanceRules.note(note, 1000), Map.of());
        } else if (state.outcome() == ApprovalRules.Outcome.REJECTED) {
            // the work stays on hold until the extra is taken out of the costs (costsChanged then finds it within the tolerance)
            w.setHoldReason(EXTRA_COST_REJECTED_HOLD);
            cs.save(w);
            cs.flush();
            step(w, "EXTRA_COST_REJECTED", WorkOrder.Status.ON_HOLD, w.getStatus(), MaintenanceRules.note(note, 1000), Map.of());
        } else {
            step(w, "APPROVAL_STEP", w.getStatus(), w.getStatus(), MaintenanceRules.note(note, 1000), Map.of());
        }
    }

    /**
     * Downtime a fault starts (reported as not usable), before any work order: the asset's open downtime, linked to the
     * fault, and DOWNTIME_STARTED on its timeline. Nothing when the asset is already down. In the caller's transaction.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void startDowntime(UUID organisationId, UUID assetId, UUID branchId, Downtime.Cause cause, UUID faultRequestId, String reason) {
        if (openDowntime(assetId) != null) return;
        Downtime d = new Downtime();
        d.setId(JavaUtils.genId());
        d.setOrganisationId(organisationId);
        d.setAssetId(assetId);
        d.setBranchId(branchId);
        d.setFaultRequestId(faultRequestId);
        d.setCause(cause == null ? Downtime.Cause.BREAKDOWN : cause);
        d.setReason(MaintenanceRules.note(reason, 1000));
        d.setStartedAt(AppTime.now());
        cs.save(d);
        cs.flush();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("cause", d.getCause().name());
        if (faultRequestId != null) data.put("faultRequestId", faultRequestId.toString());
        ledger.record(assetId, AssetEventType.DOWNTIME_STARTED, data);
    }

    // ---- who may be assigned

    /** A member who may be given the work: active, carries out work orders, reaches the branch and sector. */
    public record Assignee(UUID membershipId, String fullName, String email) {
    }

    /** {@code GET /work-orders/{id}/assignees}: the members this work order may be assigned to. */
    public List<Assignee> assignees(UUID id) {
        WorkOrder w = visible(id);
        return eligible(w.getOrganisationId(), w.getBranchId(), w.getSectorCode());
    }

    /**
     * {@code GET /maintenance/assignees?branchId=&sector=}: who may carry out work at a branch (and of a sector), for a
     * plan's default assignee; with no branch, at every branch the caller reaches. 404 {@code BRANCH_NOT_FOUND},
     * {@code SECTOR_NOT_FOUND} out of reach.
     */
    public List<Assignee> assignees(UUID branchId, String sector) {
        List<UUID> at;
        if (branchId != null) {
            try {
                branches.getReachable(branchId);
            } catch (ApiError e) {
                throw new ApiError(HttpStatus.NOT_FOUND, "Branch not found", "BRANCH_NOT_FOUND");
            }
            at = List.of(branchId);
        } else {
            // no branch: everyone who works at a branch the caller reaches
            BranchScope scope = access.scope();
            at = scope.all()
                    ? cs.sql("SELECT id FROM branch WHERE organisation_id = :org AND deleted_at IS NULL")
                    .param("org", CurrentUser.organisationId()).list(r -> (UUID) r.get(0))
                    : branches.reachableIds(scope);
        }
        String code = sector == null || sector.isBlank() ? null : sector.strip().toUpperCase(Locale.ROOT);
        if (code != null) access.requireSector(code);
        return eligible(CurrentUser.organisationId(), at, code);
    }

    private List<Assignee> eligible(UUID org, UUID branchId, String sector) {
        return eligible(org, List.of(branchId), sector);
    }

    private List<Assignee> eligible(UUID org, List<UUID> branchIds, String sector) {
        return access.recipients(org, "WORK_ORDER_EXECUTE", branchIds, sector == null ? List.of() : List.of(sector), List.of())
                .stream().map(r -> new Assignee(r.membershipId(), r.fullName(), r.email()))
                .sorted(Comparator.comparing((Assignee a) -> Objects.toString(a.fullName(), a.email()), String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    // ---- evidence

    public record Evidence(List<UUID> mediaIds) {
    }

    /**
     * {@code POST /work-orders/{id}/media}: attaches uploaded files as evidence (locked: never changed or removed),
     * until the work order is closed. 404 {@code MEDIA_NOT_FOUND}; 409 {@code MEDIA_ATTACHED}, {@code WORK_ORDER_WRONG_STATUS}.
     */
    @Transactional
    public List<MediaService.MediaView> attach(UUID id, Evidence in) {
        WorkOrder w = visible(id);
        if (EnumSet.of(WorkOrder.Status.CLOSED, WorkOrder.Status.CANCELLED, WorkOrder.Status.REJECTED).contains(w.getStatus())) {
            throw wrongStatus(w, "Evidence is added until the work order is closed.");
        }
        List<UUID> ids = in == null || in.mediaIds() == null ? List.of() : in.mediaIds().stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the files to attach.", "MEDIA_REQUIRED");
        for (UUID m : ids) media.attach(m, MEDIA_TARGET, w.getId(), true);
        step(w, "EVIDENCE_ADDED", w.getStatus(), w.getStatus(), null, Map.of("files", ids.size()));
        return media.listFor(MEDIA_TARGET, w.getId());
    }

    /** {@code GET /work-orders/{id}/media}. */
    public List<MediaService.MediaView> files(UUID id) {
        return media.listFor(MEDIA_TARGET, visible(id).getId());
    }

    // ---- the asset out of service and back

    /**
     * Takes the asset out of service for this work order: UNDER_REPAIR (its status before is kept) and downtime starts.
     * Used by the fault side too when a fault says the asset is not usable.
     */
    @Transactional(propagation = Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void takeOutOfService(WorkOrder w, Downtime.Cause cause, String reason) {
        long others = WorkOrder.query(cs.getEm()).where(WorkOrder._assetId, w.getAssetId()).andWhere(WorkOrder._outOfService, true)
                .andWhereIn(WorkOrder._status, List.copyOf(MaintenanceRules.OPEN)).andWhereIsNull(WorkOrder._deletedAt)
                .andWhere(WorkOrder._id, "<>", w.getId()).count();
        if (others > 0) {
            throw new ApiError(HttpStatus.CONFLICT, "Another work order already has this asset out of service: add the work to it.",
                    "ASSET_ALREADY_OUT");
        }
        AssetLedger.AssetRef a = ledger.find(w.getAssetId());
        OffsetDateTime now = AppTime.now();
        if (a.status() != Asset.Status.UNDER_REPAIR) w.setPriorStatus(a.status().name());
        w.setOutOfService(true);
        cs.save(w);
        cs.flush();
        Downtime open = openDowntime(w.getAssetId());
        Map<String, Object> data = eventData(w);
        data.put("cause", cause.name());
        // downtime a fault already started was announced then: this event only takes the asset out of service
        ledger.apply(w.getAssetId(), open == null ? AssetEventType.DOWNTIME_STARTED : AssetEventType.STATUS_CHANGED,
                AssetLedger.Change.none().withStatus(Asset.Status.UNDER_REPAIR), data);
        if (open == null) {
            Downtime d = new Downtime();
            d.setId(JavaUtils.genId());
            d.setOrganisationId(w.getOrganisationId());
            d.setAssetId(w.getAssetId());
            d.setBranchId(w.getBranchId());
            d.setWorkOrderId(w.getId());
            d.setFaultRequestId(w.getFaultRequestId());
            d.setCause(cause);
            d.setReason(reason);
            d.setStartedAt(now);
            cs.save(d);
        } else if (open.getWorkOrderId() == null) {
            // downtime started by the fault report: it now belongs to this work
            open.setWorkOrderId(w.getId());
            cs.save(open);
        }
        cs.flush();
        step(w, "OUT_OF_SERVICE", w.getStatus(), w.getStatus(), reason, Map.of("cause", cause.name()));
    }

    /** Back into service without the work done (cancelled, rejected, or not needed after all): the status before; downtime ends. */
    private void returnToService(WorkOrder w, String note) {
        OffsetDateTime now = AppTime.now();
        Map<String, Object> data = eventData(w);
        BigDecimal hours = endDowntime(w.getAssetId(), now);
        if (hours != null) data.put("hours", hours);
        // one event: back to the status before, and the downtime's length
        ledger.apply(w.getAssetId(), AssetEventType.DOWNTIME_ENDED, AssetLedger.Change.none().withStatus(priorStatus(w)), data);
        w.setOutOfService(false);
        cs.save(w);
        cs.flush();
        step(w, "BACK_IN_SERVICE", w.getStatus(), w.getStatus(), note, Map.of());
    }

    /** Ends the asset's open downtime; its hours, or null when none was open. */
    private BigDecimal endDowntime(UUID assetId, OffsetDateTime now) {
        Downtime d = openDowntime(assetId);
        if (d == null) return null;
        d.setEndedAt(now);
        d.setHours(MaintenanceRules.hours(d.getStartedAt(), now));
        cs.save(d);
        cs.flush();
        return d.getHours();
    }

    private Downtime openDowntime(UUID assetId) {
        return Downtime.query(cs.getEm()).where(Downtime._assetId, assetId).andWhereIsNull(Downtime._endedAt)
                .andWhereIsNull(Downtime._deletedAt).execute();
    }

    private static Asset.Status priorStatus(WorkOrder w) {
        if (w.getPriorStatus() == null) return Asset.Status.IN_USE;
        Asset.Status s = Asset.Status.valueOf(w.getPriorStatus());
        return s == Asset.Status.UNDER_REPAIR ? Asset.Status.IN_USE : s;
    }

    static Downtime.Cause cause(WorkOrder.Type type) {
        return type == WorkOrder.Type.PREVENTIVE || type == WorkOrder.Type.INSPECTION || type == WorkOrder.Type.CALIBRATION
                ? Downtime.Cause.PREVENTIVE : Downtime.Cause.BREAKDOWN;
    }

    // ---- approval and assignment helpers

    /**
     * Opens the approval of the estimate (a new round when there was one before: the estimate went up); returns true
     * when approved at once (no level applies).
     */
    private boolean openApproval(WorkOrder w, String note) {
        BigDecimal value = w.getEstimatedCost() == null ? BigDecimal.ZERO : w.getEstimatedCost();
        String kind = w.getType() == WorkOrder.Type.EMERGENCY ? WorkOrder.Type.CORRECTIVE.name() : w.getType().name();
        ApprovalService.State state = approvalState(w).steps().isEmpty()
                ? approvals.open(ApprovalRule.Subject.WORK_ORDER, w.getId(), kind, value)
                : approvals.reopen(ApprovalRule.Subject.WORK_ORDER, w.getId(), kind, value);
        if (state.outcome() == ApprovalRules.Outcome.APPROVED) {
            approved(w);
            return true;
        }
        WorkOrder.Status from = w.getStatus();
        w.setStatus(WorkOrder.Status.PENDING_APPROVAL);
        cs.save(w);
        cs.flush();
        step(w, "SUBMITTED_FOR_APPROVAL", from, w.getStatus(), MaintenanceRules.note(note, 1000), Map.of("value", value));
        return false;
    }

    private ApprovalService.State approvalState(WorkOrder w) {
        return approvals.state(ApprovalRule.Subject.WORK_ORDER, w.getId());
    }

    private void approved(WorkOrder w) {
        w.setApprovedAmount(w.getEstimatedCost() == null ? BigDecimal.ZERO : w.getEstimatedCost());
        cs.save(w);
        cs.flush();
        if (w.getAssigneeMembershipId() != null || w.getVendorId() != null) {
            toAssigned(w);
        } else if (w.getStatus() != WorkOrder.Status.OPEN) {
            WorkOrder.Status from = w.getStatus();
            w.setStatus(WorkOrder.Status.OPEN);
            cs.save(w);
            cs.flush();
            step(w, "APPROVED", from, w.getStatus(), null, Map.of());
        } else {
            step(w, "APPROVED", w.getStatus(), w.getStatus(), null, Map.of());
        }
    }

    private void toAssigned(WorkOrder w) {
        WorkOrder.Status from = w.getStatus();
        OffsetDateTime now = AppTime.now();
        w.setStatus(WorkOrder.Status.ASSIGNED);
        w.setAssignedAt(now);
        slaTimes(w, now);
        cs.save(w);
        cs.flush();
        step(w, "ASSIGNED", from, w.getStatus(), null, assignmentData(w));
    }

    /** The response and completion times from {@code from}: the contract's targets, else the organisation's, else the defaults. */
    private void slaTimes(WorkOrder w, OffsetDateTime from) {
        Map<WorkOrder.Priority, MaintenanceRules.Target> contract = null;
        ContractCover cc = contracts.getIfAvailable();
        if (w.getContractId() != null && cc != null) contract = cc.cover(w.getContractId()).map(ContractCover.Cover::targets).orElse(null);
        MaintenanceRules.Target t = MaintenanceRules.target(w.getPriority(), contract, settings.orgTargets(w.getOrganisationId()));
        w.setResponseDueAt(from.plusHours(t.responseHours()));
        w.setCompletionDueAt(from.plusHours(t.completionHours()));
    }

    private void requireAssignee(WorkOrder w, UUID membershipId) {
        boolean ok = access.recipients(w.getOrganisationId(), "WORK_ORDER_EXECUTE", List.of(w.getBranchId()), List.of(w.getSectorCode()),
                List.of()).stream().anyMatch(r -> r.membershipId().equals(membershipId));
        if (!ok) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose an active member who carries out work orders and reaches this asset.",
                    "ASSIGNEE_INVALID");
        }
    }

    private void requireVendor(UUID vendorId) {
        ThirdPartyService.ThirdPartyView v = thirdParties.get(vendorId);
        if (!v.active()) throw new ApiError(HttpStatus.CONFLICT, "This vendor is closed.", "THIRD_PARTY_CLOSED");
    }

    /** The movement "With third party" that takes the asset to the vendor (it is dispatched and received by scan as usual). */
    private void openMovement(WorkOrder w, LocalDate expectedBackOn) {
        Movement.Purpose purpose = w.getType() == WorkOrder.Type.CALIBRATION ? Movement.Purpose.CALIBRATION : Movement.Purpose.REPAIR;
        MovementService.MovementView m = movements.create(new MovementService.NewMovement(Movement.Type.THIRD_PARTY, w.getBranchId(), null,
                null, w.getVendorId(), purpose, w.getNumber(), w.getTitle(), expectedBackOn, null, null, null, null, List.of(w.getAssetId())));
        w.setMovementId(m.movement().id());
        cs.save(w);
        cs.flush();
        step(w, "MOVEMENT_OPENED", w.getStatus(), w.getStatus(), null, Map.of("movementId", m.movement().id().toString(),
                "number", m.movement().number()));
    }

    /** Cancels the work order's vendor movement that never left (it held the asset for the move). */
    private void cancelMovement(WorkOrder w, String reason) {
        MovementService.MovementView m = movements.get(w.getMovementId());
        String r = reason == null ? w.getNumber() : reason;
        movements.cancel(w.getMovementId(), new MovementService.Cancel(m.movement().version(), r.length() > 500 ? r.substring(0, 500) : r));
        step(w, "MOVEMENT_CANCELLED", w.getStatus(), w.getStatus(), null, Map.of("movementId", w.getMovementId().toString()));
    }

    private static Map<String, Object> assignmentData(WorkOrder w) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (w.getAssigneeMembershipId() != null) m.put("assigneeMembershipId", w.getAssigneeMembershipId().toString());
        if (w.getVendorId() != null) m.put("vendorId", w.getVendorId().toString());
        if (w.getContractId() != null) m.put("contractId", w.getContractId().toString());
        if (w.isOffsite()) m.put("offsite", true);
        return m;
    }

    // ---- plans

    /** The plan moves on: the asset's last service is today (and the meter reading at it). */
    private void planDone(WorkOrder w, LocalDate today) {
        PlanAssetState s = PlanAssetState.query(cs.getEm()).where(PlanAssetState._planId, w.getPlanId())
                .andWhere(PlanAssetState._assetId, w.getAssetId()).execute();
        if (s == null) return;
        MaintenancePlan plan = cs.findById(MaintenancePlan.class, w.getPlanId()).orElse(null);
        // a fixed rhythm: work done early (inside the lead time) counts for the date it was due, so that date is not
        // due again; a floating one counts from the day it was done
        boolean fixed = plan != null && plan.getBasis() == MaintenancePlan.Basis.FIXED;
        s.setLastDoneAt(fixed && w.getDueDate() != null && w.getDueDate().isAfter(today) ? w.getDueDate() : today);
        if (plan != null && plan.getMeterFieldKey() != null) {
            BigDecimal meter = w.getMeterAtCompletion() != null ? w.getMeterAtCompletion() : latestReading(w.getAssetId(), plan.getMeterFieldKey());
            if (meter != null) s.setLastDoneMeter(meter);
        }
        s.setNextDueDate(null);
        s.setNextDueMeter(null);
        s.setProjectedDueDate(null);
        cs.save(s);
        cs.flush();
    }

    private BigDecimal latestReading(UUID assetId, String key) {
        MeterReading r = MeterReading.query(cs.getEm()).where(MeterReading._assetId, assetId).andWhere(MeterReading._fieldKey, key)
                .andWhereIsNull(MeterReading._deletedAt).orderByDesc(MeterReading._readAt).limit(1).execute();
        return r == null ? null : r.getValue();
    }

    // ---- reach and views

    /** The work order, if the caller reaches it (its branch and sector; a Technician: assigned to them). 404 otherwise. */
    public WorkOrder visible(UUID id) {
        WorkOrder w = id == null ? null : WorkOrder.query(cs.getEm()).where(WorkOrder._id, id).andWhereIsNull(WorkOrder._deletedAt).execute();
        if (w == null) throw notFound();
        if (!reaches(w)) throw notFound();
        return w;
    }

    private boolean reaches(WorkOrder w) {
        if (!access.sectorScope().reaches(w.getSectorCode())) return false;
        if (technician() && !Objects.equals(w.getAssigneeMembershipId(), CurrentUser.membershipId())) return false;
        try {
            branches.getReachable(w.getBranchId());
            return true;
        } catch (ApiError e) {
            return false;
        }
    }

    /** The work order locked for this write, at the version read (400 {@code VERSION_REQUIRED}, 409 {@code VERSION_CONFLICT}). */
    public WorkOrder writable(UUID id, Long version) {
        WorkOrder w = visible(id);
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(w, LockModeType.PESSIMISTIC_WRITE);
        if (version != w.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This work order was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
        cs.getEm().lock(w, LockModeType.PESSIMISTIC_FORCE_INCREMENT);
        return w;
    }

    /** A Technician carries out only work assigned to them; others with WORK_ORDER_EXECUTE any in reach. */
    private void requireExecutor(WorkOrder w) {
        if (technician() && !Objects.equals(w.getAssigneeMembershipId(), CurrentUser.membershipId())) throw notFound();
    }

    private static boolean technician() {
        return RequestContext.find().map(c -> TECHNICIAN.equals(c.role())).orElse(false);
    }

    /** Appends to the timeline. */
    public void step(WorkOrder w, String step, WorkOrder.Status from, WorkOrder.Status to, String note, Map<String, ?> data) {
        WorkOrderStep s = new WorkOrderStep();
        s.setId(JavaUtils.genId());
        s.setOrganisationId(w.getOrganisationId());
        s.setWorkOrderId(w.getId());
        s.setStep(step);
        s.setFromStatus(from == null ? null : from.name());
        s.setToStatus(to == null ? null : to.name());
        s.setNote(note);
        s.setData(MaintenanceSettingsService.JSON.writeValueAsString(data == null ? Map.of() : data));
        s.setActorMembershipId(RequestContext.find().map(RequestContext::membershipId).orElse(null));
        s.setOccurredAt(AppTime.now());
        cs.save(s);
        cs.flush();
        for (WorkOrderListener l : listeners) l.onStep(w, step, data == null ? Map.of() : data);
    }

    /** What every ledger event of the work carries. */
    static Map<String, Object> eventData(WorkOrder w) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("workOrderId", w.getId().toString());
        d.put("number", w.getNumber());
        d.put("type", w.getType().name());
        return d;
    }

    private static void requireOnRegister(AssetLedger.AssetRef a) {
        if (a.status() == Asset.Status.DISPOSED || a.status() == Asset.Status.TRANSFERRED_OUT) {
            throw new ApiError(HttpStatus.CONFLICT, "This asset has left the organisation.", "ASSET_DISPOSED");
        }
    }

    List<WorkOrderTask> tasksOf(UUID workOrderId) {
        return WorkOrderTask.query(cs.getEm()).where(WorkOrderTask._workOrderId, workOrderId).andWhereIsNull(WorkOrderTask._deletedAt)
                .orderByAsc(WorkOrderTask._seq).list();
    }

    private List<StepView> steps(WorkOrder w) {
        List<WorkOrderStep> list = WorkOrderStep.query(cs.getEm()).where(WorkOrderStep._workOrderId, w.getId())
                .orderByAsc(WorkOrderStep._occurredAt).thenByAsc(WorkOrderStep._id).list();
        Set<UUID> actors = new HashSet<>();
        list.forEach(s -> {
            if (s.getActorMembershipId() != null) actors.add(s.getActorMembershipId());
        });
        Map<UUID, String> names = actors.isEmpty() ? Map.of() : access.memberNames(actors);
        return list.stream().map(s -> new StepView(s.getId(), s.getStep(), s.getFromStatus(), s.getToStatus(), s.getNote(),
                MaintenanceSettingsService.JSON.readTree(s.getData()), s.getActorMembershipId() == null ? null : names.get(s.getActorMembershipId()),
                s.getOccurredAt())).toList();
    }

    public WorkOrderDetail detail(WorkOrder w) {
        List<TaskView> tasks = tasksOf(w.getId()).stream().map(t -> new TaskView(t.getId(), t.getSeq(), t.getText(), t.getKind(), t.getUnit(),
                t.isFailRaisesCorrective(), t.getResult(), t.getValue(), t.getNote())).toList();
        List<DowntimeView> downtime = Downtime.query(cs.getEm()).where(Downtime._workOrderId, w.getId()).andWhereIsNull(Downtime._deletedAt)
                .orderByAsc(Downtime._startedAt).list().stream()
                .map(d -> new DowntimeView(d.getId(), d.getCause(), d.getReason(), d.getStartedAt(), d.getEndedAt(), d.getHours(), d.getWorkOrderId()))
                .toList();
        return new WorkOrderDetail(views(List.of(w)).getFirst(), tasks, steps(w), approvalState(w), downtime);
    }

    List<WorkOrderView> views(List<WorkOrder> list) {
        if (list.isEmpty()) return List.of();
        Set<UUID> members = new HashSet<>();
        list.forEach(w -> {
            if (w.getAssigneeMembershipId() != null) members.add(w.getAssigneeMembershipId());
        });
        Map<UUID, String> names = members.isEmpty() ? Map.of() : access.memberNames(members);
        Map<UUID, AssetLedger.AssetRef> assets = new HashMap<>();
        for (WorkOrder w : list) assets.computeIfAbsent(w.getAssetId(), ledger::find);
        OffsetDateTime now = AppTime.now();
        return list.stream().map(w -> {
            AssetLedger.AssetRef a = assets.get(w.getAssetId());
            boolean overdue = MaintenanceRules.OPEN.contains(w.getStatus()) && w.getCompletionDueAt() != null && w.getCompletionDueAt().isBefore(now);
            return new WorkOrderView(w.getId(), w.getNumber(), w.getType(), w.getPriority(), w.getStatus(), w.getAssetId(),
                    a == null ? null : a.code(), a == null ? null : a.name(), w.getBranchId(), w.getSectorCode(), w.getPlanId(),
                    w.getFaultRequestId(), w.getTitle(), w.getDescription(), w.isOutOfService(), w.getAssigneeMembershipId(),
                    w.getAssigneeMembershipId() == null ? null : names.get(w.getAssigneeMembershipId()), w.getVendorId(), w.getContractId(),
                    w.isOffsite(), w.getMovementId(), w.getEstimatedCost(), w.getApprovedAmount(), w.getCurrency(), w.getDueDate(),
                    w.getDueMeter(), w.getAssignedAt(), w.getResponseDueAt(), w.getCompletionDueAt(), w.getStartedAt(), w.getCompletedAt(),
                    w.getClosedAt(), w.getConditionAfter(), w.isBeyondRepair(), w.isIsImprovement(), w.getMeterAtCompletion(),
                    w.getCompletionNote(), w.getSlaResponseMet(), w.getSlaResolutionMet(), overdue, w.getHoldReason(), w.getCancelReason(),
                    w.getCreatedAt(), w.getVersion());
        }).toList();
    }

    private static String title(String title) {
        String t = title == null ? "" : title.trim();
        if (t.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the work a title.", "TITLE_REQUIRED");
        return t.length() > 200 ? t.substring(0, 200) : t;
    }

    private static String currency(String currency) {
        String c = currency.trim().toUpperCase(Locale.ROOT);
        if (!c.matches("^[A-Z]{3}$")) throw new ApiError(HttpStatus.BAD_REQUEST, "Use a 3-letter currency code.", "CURRENCY_INVALID");
        return c;
    }

    private static ApiError wrongStatus(WorkOrder w, String message) {
        return new ApiError(HttpStatus.CONFLICT, "This work order is " + MaintenanceRules.label(w.getStatus()) + ". " + message,
                "WORK_ORDER_WRONG_STATUS");
    }

    static ApiError notFound() {
        return new ApiError(HttpStatus.NOT_FOUND, "Work order not found", "WORK_ORDER_NOT_FOUND");
    }
}
