package com.pointregister.maintenance.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.maintenance.domain.*;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * A work order's costs: labour (hours at the member's rate, or a flat amount), parts issued from a store (at the store's
 * average cost when issued; returns credit the same cost back), vendor charges (the invoice amount and reference) and
 * other costs. Total = labour + parts + vendor + other.
 * <p>
 * Every change locks the work order at the version read ({@link WorkOrderService#lockForCosts}: refused once closed,
 * cancelled or rejected) and then tells it the new total ({@link WorkOrderService#costsChanged}): above the approved
 * amount by more than the tolerance, the difference goes back through approval. Recording costs needs
 * WORK_ORDER_EXECUTE; reading MAINTENANCE_VIEW (the controller).
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class WorkOrderCostService {
    private final CrudService cs;
    private final AccessService access;
    private final WorkOrderService workOrders;
    private final PartsService parts;
    private final PartStockLedger ledger;
    private final com.pointregister.audit.application.AuditService audit;

    public WorkOrderCostService(CrudService cs, AccessService access, WorkOrderService workOrders, PartsService parts, PartStockLedger ledger,
                                com.pointregister.audit.application.AuditService audit) {
        this.audit = audit;
        this.cs = cs;
        this.access = access;
        this.workOrders = workOrders;
        this.parts = parts;
        this.ledger = ledger;
    }

    // ---- requests and views

    /** {@code hours} at {@code rate} (the member's rate when left out), or a flat {@code amount}. */
    public record LabourIn(Long version, UUID membershipId, BigDecimal hours, BigDecimal rate, BigDecimal amount, LocalDate workDate,
                           String note) {
    }

    public record CostIn(Long version, WorkOrderCost.Kind kind, String description, BigDecimal amount, String reference) {
    }

    public enum PartAction { ISSUE, RETURN }

    public record PartsIn(Long version, PartAction action, UUID partId, UUID storeId, BigDecimal quantity, String note) {
    }

    public record LabourView(UUID id, UUID membershipId, String memberName, BigDecimal hours, BigDecimal rate, BigDecimal amount,
                             LocalDate workDate, String note) {
    }

    public record CostView(UUID id, WorkOrderCost.Kind kind, String description, BigDecimal amount, String reference,
                           UUID partMovementId, OffsetDateTime createdAt) {
    }

    /** A part on the work order: what is out (issued less returned) and what it cost. */
    public record PartLine(UUID partId, String partNumber, String partName, UUID storeId, String storeName, BigDecimal quantity,
                           BigDecimal amount) {
    }

    public record Costs(UUID workOrderId, String currency, BigDecimal labour, BigDecimal parts, BigDecimal vendor, BigDecimal other,
                        BigDecimal total, BigDecimal estimated, BigDecimal approved, List<LabourView> labourLines, List<CostView> costLines,
                        List<PartLine> partsOut, long version) {
    }

    // ---- reading

    /** {@code GET /work-orders/{id}/costs}. 404 {@code WORK_ORDER_NOT_FOUND}. */
    public Costs costs(UUID id) {
        return costs(workOrders.visible(id));
    }

    /** The total cost of the work orders (for the dashboards and the asset's maintenance). */
    public Map<UUID, BigDecimal> totals(Collection<UUID> workOrderIds) {
        Map<UUID, BigDecimal> out = new HashMap<>();
        if (workOrderIds.isEmpty()) return out;
        cs.sql("""
                        SELECT w, sum(a) FROM (
                          SELECT work_order_id AS w, amount AS a FROM work_order_labour WHERE work_order_id IN (:ids) AND deleted_at IS NULL
                          UNION ALL
                          SELECT work_order_id, amount FROM work_order_cost WHERE work_order_id IN (:ids) AND deleted_at IS NULL) x
                        GROUP BY w""")
                .param("ids", List.copyOf(workOrderIds))
                .list(r -> out.put((UUID) r.get(0), (BigDecimal) r.get(1)));
        return out;
    }

    // ---- labour

    /**
     * {@code POST /work-orders/{id}/labour}. 400 {@code HOURS_OR_AMOUNT}, {@code RATE_UNKNOWN} (no rate given and none
     * set for the member), {@code AMOUNT_INVALID}, {@code DATE_INVALID}; 404 {@code MEMBER_NOT_FOUND}; 409
     * {@code WORK_ORDER_WRONG_STATUS}, {@code VERSION_CONFLICT}.
     */
    @Transactional
    public Costs addLabour(UUID id, LabourIn in) {
        WorkOrder w = workOrders.lockForCosts(id, in.version());
        UUID member = in.membershipId() != null ? in.membershipId() : CurrentUser.membershipId();
        BigDecimal memberRate = rateOf(member);
        LocalDate day = in.workDate() != null ? in.workDate() : AppTime.today();
        if (day.isAfter(AppTime.today())) throw new ApiError(HttpStatus.BAD_REQUEST, "Labour is recorded for today or before.", "DATE_INVALID");
        BigDecimal hours = in.hours() == null ? null : MaintenanceRules.money(in.hours());
        BigDecimal rate = in.rate() != null ? MaintenanceRules.money(in.rate()) : memberRate;
        BigDecimal amount = labourAmount(hours, rate, in.amount() == null ? null : MaintenanceRules.money(in.amount()));
        WorkOrderLabour l = new WorkOrderLabour();
        l.setId(JavaUtils.genId());
        l.setOrganisationId(w.getOrganisationId());
        l.setWorkOrderId(w.getId());
        l.setMembershipId(member);
        l.setHours(hours);
        l.setRate(hours == null ? null : rate);
        l.setAmount(amount);
        l.setWorkDate(day);
        l.setNote(MaintenanceRules.note(in.note(), 500));
        cs.save(l);
        cs.flush();
        workOrders.step(w, "LABOUR_ADDED", w.getStatus(), w.getStatus(), null, Map.of("amount", amount, "membershipId", member.toString()));
        return changed(w);
    }

    /**
     * The labour line's amount: hours × rate, or the flat amount when no hours are given. 400 {@code HOURS_OR_AMOUNT}
     * (both or neither), {@code RATE_UNKNOWN} (hours with no rate).
     */
    static BigDecimal labourAmount(BigDecimal hours, BigDecimal rate, BigDecimal amount) {
        if ((hours == null) == (amount == null)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give the hours (at a rate) or a flat amount.", "HOURS_OR_AMOUNT");
        }
        if (amount != null) return amount.setScale(2, RoundingMode.HALF_UP);
        if (rate == null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give the hourly rate: none is set for this member.", "RATE_UNKNOWN");
        }
        return hours.multiply(rate).setScale(2, RoundingMode.HALF_UP);
    }

    /** {@code DELETE /work-orders/{id}/labour/{lineId}?version=}. 404 {@code LINE_NOT_FOUND}. */
    @Transactional
    public Costs removeLabour(UUID id, UUID lineId, Long version) {
        WorkOrder w = workOrders.lockForCosts(id, version);
        WorkOrderLabour l = WorkOrderLabour.query(cs.getEm()).where(WorkOrderLabour._id, lineId).andWhere(WorkOrderLabour._workOrderId, w.getId())
                .andWhereIsNull(WorkOrderLabour._deletedAt).execute();
        if (l == null) throw lineNotFound();
        l.setDeletedAt(AppTime.now());
        cs.save(l);
        cs.flush();
        workOrders.step(w, "LABOUR_REMOVED", w.getStatus(), w.getStatus(), null, Map.of("amount", l.getAmount()));
        return changed(w);
    }

    // ---- vendor and other costs

    /**
     * {@code POST /work-orders/{id}/costs}: a vendor charge (its invoice reference) or another cost. Parts go through
     * {@link #parts}. 400 {@code KIND_INVALID}, {@code AMOUNT_INVALID}, {@code DESCRIPTION_REQUIRED}.
     */
    @Transactional
    public Costs addCost(UUID id, CostIn in) {
        WorkOrder w = workOrders.lockForCosts(id, in.version());
        if (in.kind() == null || in.kind() == WorkOrderCost.Kind.PARTS) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A cost is VENDOR or OTHER (parts are issued from a store).", "KIND_INVALID");
        }
        BigDecimal amount = MaintenanceRules.money(in.amount());
        if (amount == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Enter the amount.", "AMOUNT_INVALID");
        String description = MaintenanceRules.note(in.description(), 300);
        if (description == null && in.kind() == WorkOrderCost.Kind.OTHER) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Say what the cost is for.", "DESCRIPTION_REQUIRED");
        }
        WorkOrderCost c = cost(w, in.kind(), description, amount, MaintenanceRules.note(in.reference(), 120), null);
        workOrders.step(w, "COST_ADDED", w.getStatus(), w.getStatus(), description, Map.of("kind", c.getKind().name(), "amount", amount));
        return changed(w);
    }

    /** {@code DELETE /work-orders/{id}/costs/{lineId}?version=}: a vendor or other cost (parts are returned instead: 409 {@code PARTS_RETURN}). */
    @Transactional
    public Costs removeCost(UUID id, UUID lineId, Long version) {
        WorkOrder w = workOrders.lockForCosts(id, version);
        WorkOrderCost c = WorkOrderCost.query(cs.getEm()).where(WorkOrderCost._id, lineId).andWhere(WorkOrderCost._workOrderId, w.getId())
                .andWhereIsNull(WorkOrderCost._deletedAt).execute();
        if (c == null) throw lineNotFound();
        if (c.getKind() == WorkOrderCost.Kind.PARTS) {
            throw new ApiError(HttpStatus.CONFLICT, "Return the parts to their store instead.", "PARTS_RETURN");
        }
        c.setDeletedAt(AppTime.now());
        cs.save(c);
        cs.flush();
        workOrders.step(w, "COST_REMOVED", w.getStatus(), w.getStatus(), c.getDescription(), Map.of("kind", c.getKind().name(),
                "amount", c.getAmount()));
        return changed(w);
    }

    // ---- parts

    /**
     * {@code POST /work-orders/{id}/parts}: parts issued from a store to the work (at the store's average cost now) or
     * returned to it (at what they cost when issued; no more than is out). 400 {@code ACTION_REQUIRED},
     * {@code QUANTITY_INVALID}, {@code RETURN_TOO_MANY}; 404 {@code PART_NOT_FOUND}, {@code STORE_NOT_FOUND}; 409
     * {@code STOCK_INSUFFICIENT}, {@code STORE_CLOSED}.
     */
    @Transactional
    public Costs parts(UUID id, PartsIn in) {
        WorkOrder w = workOrders.lockForCosts(id, in.version());
        if (in.action() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Issue or return?", "ACTION_REQUIRED");
        StockRules.requirePositive(in.quantity());
        Part part = in.action() == PartAction.ISSUE ? parts.activePart(in.partId()) : parts.partEntity(in.partId());
        Store store = parts.openStore(in.storeId());
        String note = MaintenanceRules.note(in.note(), 500);
        PartStockLedger.Context ctx = new PartStockLedger.Context(w.getId(), null, null, w.getNumber(), note);
        PartStockLedger.Moved moved;
        if (in.action() == PartAction.ISSUE) {
            moved = ledger.out(part.getId(), store.getId(), PartMovement.Type.ISSUE, in.quantity(), ctx, parts.alert(part, store));
        } else {
            Out out = outOf(w.getId(), part.getId(), store.getId());
            if (out.quantity().compareTo(in.quantity()) < 0) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Only " + out.quantity().stripTrailingZeros().toPlainString()
                        + " are out on this work order from this store.", "RETURN_TOO_MANY", Map.of("out", out.quantity()));
            }
            moved = ledger.in(part.getId(), store.getId(), PartMovement.Type.RETURN, in.quantity(), out.unitCost(), ctx);
        }
        // an issue costs the work (positive), a return credits it (negative)
        BigDecimal amount = moved.value().negate();
        cost(w, WorkOrderCost.Kind.PARTS, part.getPartNumber() + " " + part.getName() + " × "
                + in.quantity().stripTrailingZeros().toPlainString(), amount, w.getNumber(), moved.movement().getId());
        workOrders.step(w, in.action() == PartAction.ISSUE ? "PARTS_ISSUED" : "PARTS_RETURNED", w.getStatus(), w.getStatus(), note,
                Map.of("partId", part.getId().toString(), "storeId", store.getId().toString(), "quantity", in.quantity(), "amount", amount));
        return changed(w);
    }

    /** What is out on the work order of a part from a store, and the average cost it went out at. */
    private record Out(BigDecimal quantity, BigDecimal unitCost) {
    }

    private Out outOf(UUID workOrderId, UUID partId, UUID storeId) {
        Object[] row = cs.sql("""
                        SELECT COALESCE(-sum(quantity), 0) AS out_qty,
                               COALESCE(sum(CASE WHEN type = 'ISSUE' THEN -quantity * unit_cost END)
                                        / NULLIF(sum(CASE WHEN type = 'ISSUE' THEN -quantity END), 0), 0) AS out_cost
                        FROM part_movement WHERE work_order_id = :wo AND part_id = :part AND store_id = :store
                          AND type IN ('ISSUE', 'RETURN') AND deleted_at IS NULL""")
                .param("wo", workOrderId).param("part", partId).param("store", storeId)
                .list(r -> new Object[]{r.get(0), r.get(1)}).getFirst();
        return new Out((BigDecimal) row[0], ((BigDecimal) row[1]).setScale(StockRules.COST_SCALE, RoundingMode.HALF_UP));
    }

    // ---- the member's labour rate (a member setting)

    public record Rate(UUID membershipId, BigDecimal rate) {
    }

    /** {@code GET /maintenance/labour-rates/{membershipId}}. 404 {@code MEMBER_NOT_FOUND}. */
    public Rate rate(UUID membershipId) {
        requireMember(membershipId);
        return new Rate(membershipId, rateOf(membershipId));
    }

    /** {@code PUT /maintenance/labour-rates/{membershipId}}: the member's hourly rate for labour lines (null clears). */
    @Transactional
    public Rate setRate(UUID membershipId, BigDecimal rate) {
        requireMember(membershipId);
        BigDecimal r = MaintenanceRules.money(rate);
        BigDecimal before = rateOf(membershipId);
        cs.sql("UPDATE membership SET labour_rate = :rate, updated_at = now(), updated_by = :by, version = version + 1 WHERE id = :id")
                .param("rate", r).param("by", com.pointregister.config.Auditor.current()).param("id", membershipId).update();
        // native SQL: the audit listener does not see it
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("labourRate", Arrays.asList(before, r));
        audit.record(CurrentUser.organisationId(), CurrentUser.id(), "LABOUR_RATE_SET", "membership", membershipId, change);
        return new Rate(membershipId, r);
    }

    private BigDecimal rateOf(UUID membershipId) {
        List<BigDecimal> rows = cs.sql("SELECT labour_rate FROM membership WHERE id = :id AND organisation_id = :org")
                .param("id", membershipId).param("org", CurrentUser.organisationId()).list(r -> (BigDecimal) r.get(0));
        if (rows.isEmpty()) throw new ApiError(HttpStatus.NOT_FOUND, "Member not found", "MEMBER_NOT_FOUND");
        return rows.getFirst();
    }

    private void requireMember(UUID membershipId) {
        // an API key's service member has no labour rate
        if (membershipId == null || access.memberNames(List.of(membershipId)).isEmpty()
                || Boolean.TRUE.equals(cs.sql("SELECT service FROM membership WHERE id = :id").param("id", membershipId).scalar(Boolean.class))) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Member not found", "MEMBER_NOT_FOUND");
        }
    }

    // ---- helpers

    private WorkOrderCost cost(WorkOrder w, WorkOrderCost.Kind kind, String description, BigDecimal amount, String reference, UUID movementId) {
        WorkOrderCost c = new WorkOrderCost();
        c.setId(JavaUtils.genId());
        c.setOrganisationId(w.getOrganisationId());
        c.setWorkOrderId(w.getId());
        c.setKind(kind);
        c.setDescription(description == null ? null : description.length() > 300 ? description.substring(0, 300) : description);
        c.setAmount(amount);
        c.setReference(reference);
        c.setPartMovementId(movementId);
        cs.save(c);
        cs.flush();
        return c;
    }

    /** After a change: the work order told its new total (re-approval of an extra), and the costs as they now are. */
    private Costs changed(WorkOrder w) {
        Costs c = costs(w);
        workOrders.costsChanged(w, c.total());
        return costs(w);
    }

    private Costs costs(WorkOrder w) {
        List<WorkOrderLabour> labour = WorkOrderLabour.query(cs.getEm()).where(WorkOrderLabour._workOrderId, w.getId())
                .andWhereIsNull(WorkOrderLabour._deletedAt).orderByAsc(WorkOrderLabour._workDate).list();
        List<WorkOrderCost> lines = WorkOrderCost.query(cs.getEm()).where(WorkOrderCost._workOrderId, w.getId())
                .andWhereIsNull(WorkOrderCost._deletedAt).orderByAsc(WorkOrderCost._createdAt).list();
        Map<UUID, String> names = access.memberNames(labour.stream().map(WorkOrderLabour::getMembershipId).filter(Objects::nonNull).distinct().toList());
        BigDecimal labourTotal = labour.stream().map(WorkOrderLabour::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<WorkOrderCost.Kind, BigDecimal> byKind = new EnumMap<>(WorkOrderCost.Kind.class);
        for (WorkOrderCost.Kind k : WorkOrderCost.Kind.values()) byKind.put(k, BigDecimal.ZERO);
        lines.forEach(c -> byKind.merge(c.getKind(), c.getAmount(), BigDecimal::add));
        BigDecimal total = labourTotal.add(byKind.get(WorkOrderCost.Kind.PARTS)).add(byKind.get(WorkOrderCost.Kind.VENDOR))
                .add(byKind.get(WorkOrderCost.Kind.OTHER));
        return new Costs(w.getId(), w.getCurrency(), labourTotal, byKind.get(WorkOrderCost.Kind.PARTS), byKind.get(WorkOrderCost.Kind.VENDOR),
                byKind.get(WorkOrderCost.Kind.OTHER), total, w.getEstimatedCost(), w.getApprovedAmount(),
                labour.stream().map(l -> new LabourView(l.getId(), l.getMembershipId(), names.get(l.getMembershipId()), l.getHours(), l.getRate(),
                        l.getAmount(), l.getWorkDate(), l.getNote())).toList(),
                lines.stream().map(c -> new CostView(c.getId(), c.getKind(), c.getDescription(), c.getAmount(), c.getReference(),
                        c.getPartMovementId(), c.getCreatedAt())).toList(),
                partsOut(w.getId()), w.getVersion());
    }

    private List<PartLine> partsOut(UUID workOrderId) {
        return cs.sql("""
                        SELECT m.part_id, p.part_number, p.name AS part_name, m.store_id, s.name AS store_name, -sum(m.quantity) AS qty,
                               -sum(m.quantity * m.unit_cost) AS amount
                        FROM part_movement m JOIN part p ON p.id = m.part_id JOIN store s ON s.id = m.store_id
                        WHERE m.work_order_id = :wo AND m.type IN ('ISSUE', 'RETURN') AND m.deleted_at IS NULL
                        GROUP BY m.part_id, p.part_number, p.name, m.store_id, s.name ORDER BY p.part_number""")
                .param("wo", workOrderId)
                .list(r -> new PartLine((UUID) r.get(0), r.getString(1), r.getString(2), (UUID) r.get(3), r.getString(4),
                        (BigDecimal) r.get(5), ((BigDecimal) r.get(6)).setScale(2, RoundingMode.HALF_UP)));
    }

    private static ApiError lineNotFound() {
        return new ApiError(HttpStatus.NOT_FOUND, "Cost line not found", "LINE_NOT_FOUND");
    }
}
