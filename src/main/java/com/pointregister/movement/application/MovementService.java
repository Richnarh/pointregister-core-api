package com.pointregister.movement.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.access.application.SectorScope;
import com.pointregister.approval.application.ApprovalService;
import com.pointregister.approval.domain.ApprovalRule;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.catalogue.domain.AssetCategory;
import com.pointregister.config.Auditor;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.factory.SyncCursor;
import com.pointregister.location.application.LocationService;
import com.pointregister.movement.domain.*;
import com.pointregister.movement.domain.MovementRules.Action;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.organisation.domain.Branch;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * Movements: assets taken to another location of their branch, to another branch, to a third party and back, or
 * out for disposal. Each is numbered, approved when the organisation's rules ask for it, dispatched with a scan,
 * and received with a scan; what does not arrive, or arrives damaged, is a difference on the exceptions list until
 * resolved. An asset is held by one movement at a time, from the request until it is received.
 * <p>
 * A movement is seen by both ends: whoever reaches its origin or its destination branch (others get 404). A member
 * limited to some sectors sees the movements carrying at least one asset of theirs, and only those assets; acting on a
 * movement needs every one of its assets within reach.
 * <p>
 * Every step is one transaction that rolls back on any error (method-level {@code @Transactional}): a step over many
 * assets never stops halfway.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class MovementService {
    static final JsonMapper JSON = JsonMapper.builder().build();

    // ---- requests and views

    public record NewMovement(Movement.Type type, UUID fromBranchId, UUID toBranchId, UUID toLocationId, UUID thirdPartyId,
                              Movement.Purpose purpose, String reference, String notes, LocalDate expectedOn,
                              BigDecimal agreedCharges, String carrier, String vehicleRegistration, String waybillNumber,
                              List<UUID> assetIds) {
    }

    /** {@code version} is the movement's, as read. Latitude and longitude come from a phone, together or not at all. */
    public record Step(Long version, Double latitude, Double longitude, String note) {
    }

    public record ScannedItem(UUID assetId, Asset.Condition condition, Boolean damaged, String note) {
    }

    /**
     * Dispatch: every item scanned, or {@code dropUnscanned} to leave the others behind (they are released). Transport
     * details and the expected date may be given or changed here.
     */
    public record Dispatch(Long version, List<ScannedItem> items, Boolean dropUnscanned, String carrier,
                           String vehicleRegistration, String waybillNumber, LocalDate expectedOn, Double latitude,
                           Double longitude) {
    }

    /** Receipt of some or all items; {@code toLocationId} where they go (else the movement's or, back home, their own). */
    public record Receipt(Long version, List<ScannedItem> items, UUID toLocationId, Double latitude, Double longitude) {
    }

    public record DifferenceItem(UUID assetId, MovementItem.Difference kind, Asset.Condition condition, String note) {
    }

    public record Differences(Long version, List<DifferenceItem> items, Double latitude, Double longitude) {
    }

    public record Resolve(Long version, MovementItem.Resolution resolution, String note, UUID toLocationId) {
    }

    public record Extend(Long version, LocalDate expectedOn, String note) {
    }

    public record Cancel(Long version, String reason) {
    }

    /** {@code photoMediaId}: the asset's first photo (its download URL comes from {@code GET /media/{id}/download-url}). */
    public record ItemView(UUID id, UUID assetId, String code, String name, String categoryName, String sectorCode,
                           UUID photoMediaId, BigDecimal value, MovementItem.Status status, String conditionAtDispatch,
                           String conditionAtReceipt, OffsetDateTime dispatchedAt, OffsetDateTime receivedAt,
                           MovementItem.Difference difference, String differenceNote, MovementItem.Resolution resolution,
                           String resolutionNote, OffsetDateTime resolvedAt, String resolvedBy, String currency) {
    }

    public record StepView(UUID id, String step, OffsetDateTime occurredAt, String actorEmail, Double latitude,
                           Double longitude, Map<String, Object> data) {
    }

    /** A movement in a list: no items or timeline, but their counts. */
    public record MovementSummaryView(UUID id, String number, Movement.Type type, Movement.Status status,
                                      UUID fromBranchId, String fromBranchName, UUID toBranchId, String toBranchName,
                                      UUID toLocationId, UUID thirdPartyId, String thirdPartyName, Movement.Purpose purpose,
                                      String reference, LocalDate expectedOn, boolean overdue, long daysAway,
                                      BigDecimal totalValue, String currency, int items, int exceptions,
                                      OffsetDateTime requestedAt, OffsetDateTime dispatchedAt, long version,
                                      UUID orgTransferId, String toOrganisationName, Map<String, BigDecimal> valueByCurrency) {
        /** As it stood on {@code day} (an "as at" overview): expected on {@code due}, overdue against that day. */
        public MovementSummaryView dueAsAt(LocalDate due, LocalDate day) {
            return new MovementSummaryView(id, number, type, status, fromBranchId, fromBranchName, toBranchId, toBranchName, toLocationId,
                    thirdPartyId, thirdPartyName, purpose, reference, due, due != null && due.isBefore(day), daysAway, totalValue, currency,
                    items, exceptions, requestedAt, dispatchedAt, version, orgTransferId, toOrganisationName, valueByCurrency);
        }
    }

    /** {@code dispatchedBy}, {@code receivedBy}: who scanned the assets out and (last) in, from the timeline. */
    public record MovementView(MovementSummaryView movement, String notes, BigDecimal agreedCharges, String carrier,
                               String vehicleRegistration, String waybillNumber, UUID requestedByMembershipId,
                               String requestedBy, String dispatchedBy, String receivedBy, OffsetDateTime approvedAt, OffsetDateTime receivedAt,
                               OffsetDateTime completedAt, OffsetDateTime cancelledAt, String cancelReason,
                               OffsetDateTime recalledAt, boolean awaitingApproval, ApprovalService.State approval,
                               List<ItemView> items, List<StepView> timeline) {
    }

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final LocationService locations;
    private final OrgCounters counters;
    private final ThirdPartyService thirdParties;
    private final AssetPort assets;
    private final ApprovalService approvals;

    public MovementService(CrudService cs, AccessService access, BranchService branches, LocationService locations,
                           OrgCounters counters, ThirdPartyService thirdParties, AssetPort assets, ApprovalService approvals) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.locations = locations;
        this.counters = counters;
        this.thirdParties = thirdParties;
        this.assets = assets;
        this.approvals = approvals;
    }

    private List<MovementListener> listeners = List.of();

    /** Who hears of each timeline step (the outgoing webhooks); none in unit tests built by hand. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setListeners(List<MovementListener> listeners) {
        this.listeners = listeners == null ? List.of() : List.copyOf(listeners);
    }

    // ---- reading

    public PagedResult<MovementSummaryView> list(MovementFilter filter, Pageable pageable, String sort, boolean descending) {
        return list(filter, pageable, sort, descending, null);
    }

    /**
     * As above; with a {@code window} ({@code ?updatedSince=}) the same filters and reach, but the movements changed at
     * or after its time (completed and cancelled ones too unless statuses are asked for), ordered by (change time, id)
     * and paged by cursor, of at most {@code pageable}'s size; the page number and sort are not read. Soft-deleted rows
     * stay out.
     */
    public PagedResult<MovementSummaryView> list(MovementFilter filter, Pageable pageable, String sort, boolean descending,
                                                 SyncCursor.Window window) {
        MovementFilter f = filter == null ? MovementFilter.none() : filter;
        BranchScope scope = access.scope();
        SectorScope sectors = access.sectorScope();
        String branchPath = null;
        if (f.branchId() != null) branchPath = branches.getReachable(f.branchId()).getPath();
        String categoryPath = null;
        if (f.categoryId() != null) {
            AssetCategory c = cs.findById(AssetCategory.class, f.categoryId())
                    .filter(x -> x.getDeletedAt() == null && sectors.reaches(x.getSectorCode()))
                    .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Category not found with id: " + f.categoryId(), "CATEGORY_NOT_FOUND"));
            categoryPath = c.getPath();
        }
        if (f.thirdPartyId() != null) thirdParties.require(f.thirdPartyId());
        // a sector chosen narrows the sectors in reach to that one (404 SECTOR_NOT_FOUND out of reach)
        String sector = sector(f.sector());
        List<String> sectorCodes = sector != null ? List.of(sector) : sectors.all() ? null : sectors.filter(sectors.codes());
        MovementListSql.Context context = new MovementListSql.Context(CurrentUser.organisationId(),
                scope.all() ? null : branches.reachableIds(scope), sectorCodes, branchPath, categoryPath, today());
        MovementListSql.Query query = MovementListSql.build(f, context, sort, descending, window);
        var sql = Movement.query(cs.getEm()).nativeQuery(query.sql());
        query.params().forEach(sql::param);
        if (window != null) {
            int size = pageable.getPageSize();
            SyncCursor.Page<Movement> slice = SyncCursor.Page.of(sql.setMaxResults(size + 1).list(), size,
                    m -> SyncCursor.of(SyncCursor.changedAt(m.getUpdatedAt(), m.getCreatedAt()), m.getId()));
            PagedResult<Movement> result = Pagination.syncResult(slice, size);
            return Pagination.withContent(result, summaries(slice.items(), sector));
        }
        long total = sql.count();
        List<Movement> page = total == 0 ? List.of()
                : sql.setFirstResult((int) pageable.getOffset()).setMaxResults(pageable.getPageSize()).list();
        PagedResult<Movement> result = new PagedResult<>(page, pageable.getPageNumber(), pageable.getPageSize(), total,
                (int) Math.ceil((double) total / pageable.getPageSize()));
        return Pagination.withContent(result, summaries(page, sector));
    }

    public MovementView get(UUID id) {
        return view(visible(id));
    }

    /** A branch a movement may go to. */
    public record Destination(UUID id, String name, UUID parentId) {
    }

    /**
     * The organisation's open branches, for choosing where a movement goes: a sender limited to some branches may still
     * send to any branch of the organisation (only names and the tree, nothing of what is in them). By name.
     */
    public List<Destination> destinations() {
        return Branch.query(cs.getEm())
                .where(Branch._organisationId, CurrentUser.organisationId())
                .andWhere(Branch._status, Branch.Status.ACTIVE)
                .andWhereIsNull(Branch._deletedAt)
                .orderByAsc(Branch._name)
                .list().stream().map(b -> new Destination(b.getId(), b.getName(), b.getParentId())).toList();
    }

    /** A sector asked for: upper-cased, and within the person's sectors (404 {@code SECTOR_NOT_FOUND} otherwise); null for none. */
    String sector(String input) {
        if (input == null || input.isBlank()) return null;
        String code = input.strip().toUpperCase(java.util.Locale.ROOT);
        access.requireSector(code);
        return code;
    }

    /** Sort keys for {@link #list}. */
    public static Set<String> sorts() {
        return MovementListSql.SORTS.keySet();
    }

    // ---- requesting

    /**
     * Requests a movement of these assets, all from one branch. It is approved at once unless the organisation's
     * rules ask for approval at its value. Each asset must be where it can be moved from (not disposed of, missing,
     * in transit or with a third party) and in no other open movement.
     */
    @Transactional
    public MovementView create(NewMovement in) {
        if (in.type() == null) throw bad("Choose the kind of movement.", "TYPE_REQUIRED");
        List<UUID> ids = in.assetIds() == null ? List.of()
                : new ArrayList<>(new LinkedHashSet<>(in.assetIds().stream().filter(Objects::nonNull).toList()));
        if (ids.isEmpty()) throw bad("Choose the assets to move.", "ASSETS_REQUIRED");
        if (ids.size() > MovementRules.MAX_ITEMS) throw bad("At most " + MovementRules.MAX_ITEMS + " assets in one movement.", "TOO_MANY_ASSETS");

        Map<UUID, AssetPort.AssetInfo> found = assets.requireReachable(ids);
        Set<UUID> fromBranches = new HashSet<>();
        found.values().forEach(a -> fromBranches.add(a.branchId()));
        if (fromBranches.size() > 1) throw bad("The assets are in different branches: make one movement per branch.", "ASSETS_IN_SEVERAL_BRANCHES");
        UUID from = fromBranches.iterator().next();
        if (in.fromBranchId() != null && !in.fromBranchId().equals(from)) {
            throw bad("The assets are not in the branch the movement starts from.", "ASSET_NOT_IN_BRANCH");
        }
        Branch fromBranch = branches.getReachable(from);
        if (fromBranch.getStatus() != Branch.Status.ACTIVE) {
            throw new ApiError(HttpStatus.CONFLICT, "A closed branch sends no movements.", "BRANCH_CLOSED");
        }
        List<UUID> unmovable = found.values().stream().filter(a -> !movable(a.status())).map(AssetPort.AssetInfo::id).toList();
        if (!unmovable.isEmpty()) {
            throw new ApiError(HttpStatus.CONFLICT, "Some assets cannot be moved now (disposed of, missing, in transit or "
                    + "with a third party).", "ASSET_NOT_MOVABLE", Map.of("assetIds", unmovable));
        }
        // held by another movement (MovementHolds), a hand-over, a stock-take or an exit: 409 ASSET_HELD
        assets.requireFree(ids, null);
        if (in.type() == Movement.Type.DISPOSAL) requireNoCustodian(found.values());

        Movement m = new Movement();
        m.setOrganisationId(CurrentUser.organisationId());
        m.setType(in.type());
        m.setFromBranchId(from);
        LocalDate today = today();
        if (in.expectedOn() != null && in.expectedOn().isBefore(today)) throw bad("The expected date cannot be in the past.", "DATE_INVALID");
        switch (in.type()) {
            case WITHIN_BRANCH -> {
                if (in.toLocationId() == null) throw bad("Choose the location the assets go to.", "LOCATION_REQUIRED");
                requireOpenLocation(in.toLocationId(), from);
                m.setToBranchId(from);
                m.setToLocationId(in.toLocationId());
            }
            case BRANCH_TO_BRANCH -> {
                if (in.toBranchId() == null) throw bad("Choose the branch the assets go to.", "BRANCH_REQUIRED");
                if (in.toBranchId().equals(from)) throw bad("For a move within the branch, choose a location instead.", "SAME_BRANCH");
                Branch to = requireDestination(in.toBranchId());
                m.setToBranchId(to.getId());
                if (in.toLocationId() != null) {
                    requireOpenLocation(in.toLocationId(), to.getId());
                    m.setToLocationId(in.toLocationId());
                }
            }
            case THIRD_PARTY -> {
                if (in.thirdPartyId() == null) throw bad("Choose the third party.", "THIRD_PARTY_REQUIRED");
                if (in.purpose() == null) throw bad("Choose the purpose: repair, hire, loan, calibration or contract work.", "PURPOSE_REQUIRED");
                if (in.expectedOn() == null) throw bad("Choose the expected return date.", "DATE_REQUIRED");
                m.setThirdPartyId(thirdParties.requireActive(in.thirdPartyId()).getId());
            }
            case DISPOSAL -> {
                if (in.thirdPartyId() != null) m.setThirdPartyId(thirdParties.requireActive(in.thirdPartyId()).getId());
            }
            // opened by the transfer's dispatch, never requested here
            case ORG_TRANSFER -> throw bad("A hand-over to another organisation is dispatched from its transfer.", "TYPE_NOT_ALLOWED");
        }
        if (in.toLocationId() != null && m.getToLocationId() == null) {
            throw bad("A location is chosen only for a move to a branch.", "LOCATION_NOT_ALLOWED");
        }
        if (in.agreedCharges() != null && in.agreedCharges().signum() < 0) throw bad("Charges cannot be negative.", "CHARGES_INVALID");
        m.setPurpose(in.purpose());
        m.setReference(text(in.reference(), 100, "The reference", "REFERENCE_TOO_LONG"));
        m.setNotes(text(in.notes(), 2000, "The notes", "NOTES_TOO_LONG"));
        m.setExpectedOn(in.expectedOn());
        m.setAgreedCharges(in.agreedCharges());
        m.setCarrier(text(in.carrier(), 200, "The carrier", "CARRIER_TOO_LONG"));
        m.setVehicleRegistration(text(in.vehicleRegistration(), 40, "The vehicle registration", "VEHICLE_TOO_LONG"));
        m.setWaybillNumber(text(in.waybillNumber(), 100, "The waybill number", "WAYBILL_TOO_LONG"));
        BigDecimal total = found.values().stream().map(a -> a.cost() == null ? BigDecimal.ZERO : a.cost())
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        m.setTotalValue(total);
        String currency = found.values().stream().map(AssetPort.AssetInfo::currency).filter(Objects::nonNull).findFirst().orElse("GHS");
        m.setCurrency(currency);
        m.setRequestedByMembershipId(CurrentUser.membershipId());
        OffsetDateTime now = AppTime.now();
        m.setRequestedAt(now);
        m.setNumber(MovementRules.number(today.getYear(), counters.next(m.getOrganisationId(), MovementRules.counterName(today.getYear()))));
        m.setStatus(Movement.Status.REQUESTED);
        m.ensureId();
        cs.save(m);

        for (UUID assetId : ids) {
            AssetPort.AssetInfo a = found.get(assetId);
            MovementItem item = new MovementItem();
            item.setOrganisationId(m.getOrganisationId());
            item.setMovementId(m.getId());
            item.setAssetId(assetId);
            item.setFromLocationId(a.locationId());
            item.setPriorStatus(a.status().name());
            item.setValue(a.cost());
            cs.save(item);
        }
        try {
            cs.flush();
        } catch (jakarta.persistence.PersistenceException | org.springframework.dao.DataIntegrityViolationException e) {
            // another request took one of these assets at the same moment: the unique index on held items decides
            throw held(ids);
        }
        step(m, "REQUESTED", null, null, Map.of());
        ApprovalService.State approval = approvals.open(ApprovalRule.Subject.MOVEMENT, m.getId(), m.getType().name(), total);
        if (approval.outcome() == com.pointregister.approval.application.ApprovalRules.Outcome.APPROVED) {
            m.setStatus(Movement.Status.APPROVED);
            m.setApprovedAt(now);
            cs.save(m);
            step(m, "APPROVED", null, null, Map.of("automatic", true));
        }
        cs.flush();
        return view(m);
    }

    // ---- the steps

    /**
     * Approves: the next approval the rules ask for (APPROVED once all are given). Only by someone who reaches the
     * branch it leaves from (404 otherwise) and who did not request it (409 {@code SELF_APPROVAL}).
     */
    @Transactional
    public MovementView approve(UUID id, Step in) {
        Movement m = lockActionable(id, in.version(), Action.APPROVE);
        checkPlace(in.latitude(), in.longitude());
        requireOrigin(m);
        String note = text(in.note(), 1000, "The note", "NOTE_TOO_LONG");
        ApprovalService.State state = approvals.decide(ApprovalRule.Subject.MOVEMENT, m.getId(), true, note, ends(m), sectorsOf(m));
        step(m, "APPROVAL_GIVEN", in.latitude(), in.longitude(), note(note));
        if (state.outcome() == com.pointregister.approval.application.ApprovalRules.Outcome.APPROVED) {
            m.setStatus(Movement.Status.APPROVED);
            m.setApprovedAt(AppTime.now());
            touch(m);
            step(m, "APPROVED", null, null, Map.of());
        } else {
            touch(m);
        }
        return view(m);
    }

    /** Rejects a requested movement (a note says why): it is cancelled and its assets released. */
    @Transactional
    public MovementView reject(UUID id, Step in) {
        Movement m = lockActionable(id, in.version(), Action.APPROVE);
        checkPlace(in.latitude(), in.longitude());
        requireOrigin(m);
        String note = text(in.note(), 1000, "The note", "NOTE_TOO_LONG");
        approvals.decide(ApprovalRule.Subject.MOVEMENT, m.getId(), false, note, ends(m), sectorsOf(m));
        release(m);
        m.setStatus(Movement.Status.CANCELLED);
        m.setCancelledAt(AppTime.now());
        m.setCancelReason(note == null ? null : "Rejected: " + (note.length() > 480 ? note.substring(0, 480) : note));
        touch(m);
        step(m, "REJECTED", in.latitude(), in.longitude(), note(note));
        return view(m);
    }

    /** Scans the assets out: IN_TRANSIT, or WITH_THIRD_PARTY for a third party. */
    @Transactional
    public MovementView dispatch(UUID id, Dispatch in) {
        Movement m = lockActionable(id, in.version(), Action.DISPATCH);
        checkPlace(in.latitude(), in.longitude());
        List<MovementItem> items = items(m.getId());
        Map<UUID, ScannedItem> scanned = scannedByAsset(in.items(), items);
        List<UUID> missing = items.stream().map(MovementItem::getAssetId).filter(a -> !scanned.containsKey(a)).toList();
        boolean drop = Boolean.TRUE.equals(in.dropUnscanned());
        if (!missing.isEmpty() && !drop) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Scan every asset, or leave the unscanned ones behind.", "ITEMS_NOT_SCANNED",
                    Map.of("assetIds", missing));
        }
        if (scanned.isEmpty()) throw bad("Scan at least one asset.", "ITEMS_NOT_SCANNED");
        if (in.expectedOn() != null && in.expectedOn().isBefore(today())) throw bad("The expected date cannot be in the past.", "DATE_INVALID");
        String carrier = in.carrier() == null ? m.getCarrier() : text(in.carrier(), 200, "The carrier", "CARRIER_TOO_LONG");
        String vehicle = in.vehicleRegistration() == null ? m.getVehicleRegistration()
                : text(in.vehicleRegistration(), 40, "The vehicle registration", "VEHICLE_TOO_LONG");
        String waybill = in.waybillNumber() == null ? m.getWaybillNumber() : text(in.waybillNumber(), 100, "The waybill number", "WAYBILL_TOO_LONG");
        requireOrigin(m);
        Map<UUID, AssetPort.AssetInfo> now = assets.read(scanned.keySet());
        List<UUID> moved = now.values().stream().filter(a -> !a.branchId().equals(m.getFromBranchId()) || !movable(a.status()))
                .map(AssetPort.AssetInfo::id).toList();
        if (!moved.isEmpty()) {
            throw new ApiError(HttpStatus.CONFLICT, "Some assets are no longer where the movement takes them from.", "ASSET_NOT_MOVABLE",
                    Map.of("assetIds", moved));
        }

        assets.requireFree(scanned.keySet(), m.getId());
        if (m.getType() == Movement.Type.DISPOSAL) requireNoCustodian(now.values());

        OffsetDateTime at = AppTime.now();
        Movement.Status next = MovementRules.dispatched(m.getType());
        // a disposal keeps the asset's status: the exit that disposes of it (and completes the movement) takes it from there
        Asset.Status assetStatus = m.getType() == Movement.Type.DISPOSAL ? null
                : next == Movement.Status.WITH_THIRD_PARTY ? Asset.Status.WITH_THIRD_PARTY : Asset.Status.IN_TRANSIT;
        AssetEventType event = next == Movement.Status.WITH_THIRD_PARTY ? AssetEventType.SENT_TO_THIRD_PARTY : AssetEventType.MOVEMENT_DISPATCHED;
        int dropped = 0;
        BigDecimal total = BigDecimal.ZERO;
        for (MovementItem item : items) {
            ScannedItem s = scanned.get(item.getAssetId());
            if (s == null) {
                // left behind: released, no longer part of the movement
                item.setHeld(false);
                item.setDeletedAt(at);
                cs.save(item);
                dropped++;
                continue;
            }
            assets.apply(item.getAssetId(), event, assetStatus, s.condition(), ledgerData(m, s.note()));
            item.setStatus(MovementItem.Status.DISPATCHED);
            item.setDispatchedAt(at);
            if (s.condition() != null) item.setConditionAtDispatch(s.condition().name());
            else item.setConditionAtDispatch(name(now.get(item.getAssetId()).condition()));
            cs.save(item);
            if (item.getValue() != null) total = total.add(item.getValue());
        }
        m.setTotalValue(total);
        m.setCarrier(carrier);
        m.setVehicleRegistration(vehicle);
        m.setWaybillNumber(waybill);
        LocalDate expected = in.expectedOn() != null ? in.expectedOn() : m.getExpectedOn();
        if (expected == null) expected = MovementRules.expectedOn(null, at.toLocalDate(), expectedDays(m.getFromBranchId(), m.getToBranchId()));
        m.setExpectedOn(expected);
        m.setStatus(next);
        m.setDispatchedAt(at);
        touch(m);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("assets", scanned.size());
        if (dropped > 0) data.put("leftBehind", dropped);
        data.put("expectedOn", expected.toString());
        step(m, "DISPATCHED", in.latitude(), in.longitude(), data);
        return view(m);
    }

    /**
     * Scans assets in at the destination (or back from the third party). Each is placed, its status as before the
     * dispatch; one marked damaged is received with a DAMAGED difference. The movement completes once nothing is on
     * the way and nothing is unresolved.
     */
    @Transactional
    public MovementView receive(UUID id, Receipt in) {
        Movement m = lockActionable(id, in.version(), Action.RECEIVE);
        checkPlace(in.latitude(), in.longitude());
        requireReceiver(m);
        List<MovementItem> items = items(m.getId());
        Map<UUID, ScannedItem> scanned = scannedByAsset(in.items(), items);
        if (scanned.isEmpty()) throw bad("Scan at least one asset.", "ITEMS_NOT_SCANNED");
        List<UUID> notOnTheWay = items.stream().filter(i -> scanned.containsKey(i.getAssetId())
                && i.getStatus() != MovementItem.Status.DISPATCHED).map(MovementItem::getAssetId).toList();
        if (!notOnTheWay.isEmpty()) {
            throw new ApiError(HttpStatus.CONFLICT, "Some assets were already received or reported short.", "ITEM_NOT_ON_THE_WAY",
                    Map.of("assetIds", notOnTheWay));
        }
        for (ScannedItem s : scanned.values()) {
            if (Boolean.TRUE.equals(s.damaged()) && s.condition() == null) {
                throw bad("Give the condition of a damaged asset.", "CONDITION_REQUIRED");
            }
        }
        UUID location = receiptLocation(m, in.toLocationId());
        UUID branch = m.getType() == Movement.Type.THIRD_PARTY ? m.getFromBranchId() : m.getToBranchId();
        AssetEventType event = m.getType() == Movement.Type.THIRD_PARTY ? AssetEventType.RETURNED_FROM_THIRD_PARTY
                : AssetEventType.MOVEMENT_RECEIVED;
        // a code that cannot follow its asset into the branch stops the receipt before anything moves
        for (UUID assetId : scanned.keySet()) assets.checkCodeFollows(assetId, branch);

        OffsetDateTime at = AppTime.now();
        int damaged = 0;
        for (MovementItem item : items) {
            ScannedItem s = scanned.get(item.getAssetId());
            if (s == null) continue;
            // back from a third party with no location given: where it was before
            UUID place = location != null ? location : m.getType() == Movement.Type.THIRD_PARTY ? item.getFromLocationId() : null;
            assets.place(item.getAssetId(), branch, place, Asset.Status.valueOf(item.getPriorStatus()),
                    Boolean.TRUE.equals(s.damaged()) ? null : s.condition(), event, ledgerData(m, s.note()));
            item.setStatus(MovementItem.Status.RECEIVED);
            item.setReceivedAt(at);
            item.setHeld(false);
            if (s.condition() != null) item.setConditionAtReceipt(s.condition().name());
            if (Boolean.TRUE.equals(s.damaged())) {
                assets.apply(item.getAssetId(), AssetEventType.DAMAGE_REPORTED, null, s.condition(), ledgerData(m, s.note()));
                item.setDifference(MovementItem.Difference.DAMAGED);
                item.setDifferenceNote(text(s.note(), 1000, "The note", "NOTE_TOO_LONG"));
                item.setReportedAt(at);
                damaged++;
            }
            cs.save(item);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("assets", scanned.size());
        if (damaged > 0) data.put("damaged", damaged);
        if (location != null) data.put("locationId", location.toString());
        step(m, m.getType() == Movement.Type.THIRD_PARTY ? "RETURNED" : "RECEIVED", in.latitude(), in.longitude(), data);
        settle(m, items, at);
        return view(m);
    }

    /**
     * Reports what did not arrive (SHORT: the asset becomes MISSING) or arrived damaged (DAMAGED, on an item already
     * received: its condition changes). Both stay on the exceptions list until resolved.
     */
    @Transactional
    public MovementView reportDifferences(UUID id, Differences in) {
        Movement m = lockActionable(id, in.version(), Action.REPORT_DIFFERENCE);
        checkPlace(in.latitude(), in.longitude());
        requireReceiver(m);
        if (in.items() == null || in.items().isEmpty()) throw bad("Choose the assets with a difference.", "ITEMS_REQUIRED");
        List<MovementItem> items = items(m.getId());
        Map<UUID, MovementItem> byAsset = new HashMap<>();
        items.forEach(i -> byAsset.put(i.getAssetId(), i));
        Set<UUID> seen = new HashSet<>();
        for (DifferenceItem d : in.items()) {
            if (d == null || d.assetId() == null || d.kind() == null) throw bad("Give each asset and whether it is short or damaged.", "DIFFERENCE_INVALID");
            MovementItem item = byAsset.get(d.assetId());
            if (item == null) throw new ApiError(HttpStatus.BAD_REQUEST, "That asset is not in this movement.", "ITEM_NOT_IN_MOVEMENT",
                    Map.of("assetIds", List.of(d.assetId())));
            if (!seen.add(d.assetId())) throw bad("Each asset once.", "DIFFERENCE_INVALID");
            if (item.getDifference() != null) {
                throw new ApiError(HttpStatus.CONFLICT, "A difference is already reported for that asset.", "DIFFERENCE_REPORTED",
                        Map.of("assetIds", List.of(d.assetId())));
            }
            if (d.kind() == MovementItem.Difference.SHORT && item.getStatus() != MovementItem.Status.DISPATCHED) {
                throw new ApiError(HttpStatus.CONFLICT, "Only an asset still on the way can be short.", "ITEM_NOT_ON_THE_WAY",
                        Map.of("assetIds", List.of(d.assetId())));
            }
            if (d.kind() == MovementItem.Difference.DAMAGED) {
                if (item.getStatus() != MovementItem.Status.RECEIVED) {
                    throw new ApiError(HttpStatus.CONFLICT, "Receive the asset first, then report the damage.", "ITEM_NOT_RECEIVED",
                            Map.of("assetIds", List.of(d.assetId())));
                }
                if (d.condition() == null) throw bad("Give the condition of a damaged asset.", "CONDITION_REQUIRED");
            }
            text(d.note(), 1000, "The note", "NOTE_TOO_LONG");
        }

        OffsetDateTime at = AppTime.now();
        int shortCount = 0, damagedCount = 0;
        for (DifferenceItem d : in.items()) {
            MovementItem item = byAsset.get(d.assetId());
            Map<String, Object> data = ledgerData(m, d.note());
            if (d.kind() == MovementItem.Difference.SHORT) {
                assets.apply(item.getAssetId(), AssetEventType.REPORTED_SHORT, Asset.Status.MISSING, null, data);
                item.setStatus(MovementItem.Status.SHORT);
                shortCount++;
            } else {
                assets.apply(item.getAssetId(), AssetEventType.DAMAGE_REPORTED, null, d.condition(), data);
                item.setConditionAtReceipt(d.condition().name());
                damagedCount++;
            }
            item.setDifference(d.kind());
            item.setDifferenceNote(JavaUtils.trimToNull(d.note()));
            item.setReportedAt(at);
            cs.save(item);
        }
        step(m, "DIFFERENCE_REPORTED", in.latitude(), in.longitude(), Map.of("short", shortCount, "damaged", damagedCount));
        settle(m, items, at);
        return view(m);
    }

    /**
     * Resolves one difference. FOUND (a shortage): the asset arrives after all, at the destination. REPAIRED,
     * CLAIMED or WRITTEN_OFF: it leaves the exceptions list as it is (a written-off asset stays missing until its
     * exit is recorded). The movement completes when nothing is left on the way or unresolved.
     */
    @Transactional
    public MovementView resolve(UUID id, UUID itemId, Resolve in) {
        Movement m = lockVisible(id, in.version());
        if (m.getStatus() != Movement.Status.RECEIVED && m.getStatus() != Movement.Status.IN_TRANSIT
                && m.getStatus() != Movement.Status.WITH_THIRD_PARTY) {
            MovementRules.check(Action.REPORT_DIFFERENCE, m.getType(), m.getStatus());
        }
        requireReceiver(m);
        List<MovementItem> items = items(m.getId());
        MovementItem item = items.stream().filter(i -> i.getId().equals(itemId)).findFirst()
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Item not found with id: " + itemId, "ITEM_NOT_FOUND"));
        if (!item.isException()) {
            throw new ApiError(HttpStatus.CONFLICT, "That item has no open difference.", "NO_OPEN_DIFFERENCE");
        }
        MovementRules.checkResolution(item.getDifference(), in.resolution());
        String note = text(in.note(), 1000, "The note", "NOTE_TOO_LONG");
        UUID location = in.resolution() == MovementItem.Resolution.FOUND ? receiptLocation(m, in.toLocationId()) : null;
        if (in.toLocationId() != null && in.resolution() != MovementItem.Resolution.FOUND) {
            throw bad("A location is given only for an asset found.", "LOCATION_NOT_ALLOWED");
        }

        OffsetDateTime at = AppTime.now();
        Map<String, Object> data = ledgerData(m, note);
        data.put("resolution", in.resolution().name());
        if (in.resolution() == MovementItem.Resolution.FOUND) {
            UUID branch = MovementRules.returnsHome(m.getType()) ? m.getFromBranchId() : m.getToBranchId();
            UUID place = location != null ? location : MovementRules.returnsHome(m.getType()) ? item.getFromLocationId() : null;
            assets.checkCodeFollows(item.getAssetId(), branch);
            assets.place(item.getAssetId(), branch, place, Asset.Status.valueOf(item.getPriorStatus()), null,
                    AssetEventType.FOUND, data);
        } else {
            assets.record(item.getAssetId(), AssetEventType.MOVEMENT_DIFFERENCE_RESOLVED, data);
        }
        item.setResolution(in.resolution());
        item.setResolutionNote(note);
        item.setResolvedAt(at);
        item.setResolvedBy(Auditor.current());
        item.setHeld(false);
        cs.save(item);
        step(m, "DIFFERENCE_RESOLVED", null, null, Map.of("itemId", itemId.toString(), "resolution", in.resolution().name()));
        settle(m, items, at);
        return view(m);
    }

    /** A later expected date (arrival or return). */
    @Transactional
    public MovementView extend(UUID id, Extend in) {
        Movement m = lockActionable(id, in.version(), Action.EXTEND);
        MovementRules.checkExtension(m.getExpectedOn(), in.expectedOn(), today());
        String note = text(in.note(), 1000, "The note", "NOTE_TOO_LONG");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("from", m.getExpectedOn() == null ? null : m.getExpectedOn().toString());
        data.put("to", in.expectedOn().toString());
        if (note != null) data.put("note", note);
        m.setExpectedOn(in.expectedOn());
        touch(m);
        step(m, "EXTENDED", null, null, data);
        return view(m);
    }

    /** Asks for the assets back from the third party before the expected date; they come back with a receipt. */
    @Transactional
    public MovementView recall(UUID id, Step in) {
        Movement m = lockActionable(id, in.version(), Action.RECALL);
        checkPlace(in.latitude(), in.longitude());
        requireOrigin(m);
        String note = text(in.note(), 1000, "The note", "NOTE_TOO_LONG");
        m.setRecalledAt(AppTime.now());
        touch(m);
        for (MovementItem item : items(m.getId())) {
            if (item.getStatus() == MovementItem.Status.DISPATCHED) assets.record(item.getAssetId(), AssetEventType.MOVEMENT_RECALLED, ledgerData(m, note));
        }
        step(m, "RECALLED", in.latitude(), in.longitude(), note(note));
        return view(m);
    }

    /**
     * Closes a movement: one RECEIVED whose differences are all resolved, or a disposal whose assets have all been
     * disposed of (409 {@code DIFFERENCES_OPEN} / {@code ASSETS_NOT_DISPOSED} otherwise).
     */
    @Transactional
    public MovementView complete(UUID id, Step in) {
        Movement m = lockActionable(id, in.version(), Action.COMPLETE);
        if (m.getType() == Movement.Type.DISPOSAL) requireOrigin(m); else requireReceiver(m);
        List<MovementItem> items = items(m.getId());
        if (m.getType() == Movement.Type.DISPOSAL) {
            Map<UUID, AssetPort.AssetInfo> now = assets.read(items.stream().map(MovementItem::getAssetId).toList());
            List<UUID> left = items.stream().map(MovementItem::getAssetId)
                    .filter(a -> now.get(a) != null && now.get(a).status() != Asset.Status.DISPOSED).toList();
            if (!left.isEmpty()) {
                throw new ApiError(HttpStatus.CONFLICT, "Record the exit of every asset first.", "ASSETS_NOT_DISPOSED", Map.of("assetIds", left));
            }
        } else if (items.stream().anyMatch(MovementItem::isException)) {
            throw new ApiError(HttpStatus.CONFLICT, "Resolve every difference first.", "DIFFERENCES_OPEN");
        }
        OffsetDateTime at = AppTime.now();
        release(m);
        m.setStatus(Movement.Status.COMPLETED);
        m.setCompletedAt(at);
        touch(m);
        step(m, "COMPLETED", null, null, note(text(in.note(), 1000, "The note", "NOTE_TOO_LONG")));
        return view(m);
    }

    /** Cancels a movement not yet dispatched; its assets are released. */
    @Transactional
    public MovementView cancel(UUID id, Cancel in) {
        Movement m = lockActionable(id, in.version(), Action.CANCEL);
        requireOrigin(m);
        String reason = text(in.reason(), 500, "The reason", "REASON_TOO_LONG");
        OffsetDateTime at = AppTime.now();
        release(m);
        approvals.cancel(ApprovalRule.Subject.MOVEMENT, m.getId());
        m.setStatus(Movement.Status.CANCELLED);
        m.setCancelledAt(at);
        m.setCancelReason(reason);
        touch(m);
        step(m, "CANCELLED", null, null, note(reason));
        return view(m);
    }

    // ---- the hand-over of a transfer to another organisation (the transfer module's dispatch and receipt)

    /** The transfer's dispatch: each asset scanned out (its condition and a note) and the transport. */
    public record TransferDispatch(UUID orgTransferId, String transferNumber, String receiverName, UUID fromBranchId,
                                   List<ScannedItem> items, String carrier, String vehicleRegistration, String waybillNumber,
                                   LocalDate expectedOn, Double latitude, Double longitude) {
    }

    public record TransferMovement(UUID id, String number) {
    }

    /** What became of an asset handed over: received by the other organisation, short on arrival, or refused and back. */
    public enum TransferOutcome { RECEIVED, SHORT, REFUSED }

    public record TransferLine(UUID assetId, TransferOutcome outcome, Asset.Condition condition, String note) {
    }

    /**
     * Opens and dispatches the hand-over movement of an accepted transfer, in the sender's transaction: numbered,
     * approved by the transfer's own approvals, and every asset scanned out at once (IN_TRANSIT). The transfer module
     * has checked the transfer, its branch and that nothing but the transfer itself holds the assets; here each asset
     * must still be in that branch, movable (409 {@code ASSET_NOT_MOVABLE}) and with no custodian (409
     * {@code ASSET_IN_CUSTODY}). 400 {@code DATE_INVALID},
     * {@code GPS_INVALID}, {@code ITEMS_INVALID}, text too long.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public TransferMovement openForTransfer(TransferDispatch in) {
        checkPlace(in.latitude(), in.longitude());
        Map<UUID, ScannedItem> scanned = new LinkedHashMap<>();
        for (ScannedItem s : in.items() == null ? List.<ScannedItem>of() : in.items()) {
            if (s == null || s.assetId() == null || scanned.put(s.assetId(), s) != null) throw bad("Each asset once.", "ITEMS_INVALID");
            text(s.note(), 1000, "The note", "NOTE_TOO_LONG");
        }
        if (scanned.isEmpty()) throw bad("Scan at least one asset.", "ITEMS_NOT_SCANNED");
        if (scanned.size() > MovementRules.MAX_ITEMS) throw bad("At most " + MovementRules.MAX_ITEMS + " assets in one movement.", "TOO_MANY_ASSETS");
        LocalDate today = today();
        if (in.expectedOn() != null && in.expectedOn().isBefore(today)) throw bad("The expected date cannot be in the past.", "DATE_INVALID");
        Map<UUID, AssetPort.AssetInfo> found = assets.read(scanned.keySet());
        List<UUID> unmovable = scanned.keySet().stream().filter(id -> {
            AssetPort.AssetInfo a = found.get(id);
            return a == null || !a.branchId().equals(in.fromBranchId()) || !movable(a.status());
        }).toList();
        if (!unmovable.isEmpty()) {
            throw new ApiError(HttpStatus.CONFLICT, "Some assets are no longer where the transfer takes them from.", "ASSET_NOT_MOVABLE",
                    Map.of("assetIds", unmovable));
        }
        // the assets leave the organisation: taken back from their custodians first, as for a disposal
        requireNoCustodian(found.values());
        OffsetDateTime now = AppTime.now();
        Movement m = new Movement();
        m.setOrganisationId(CurrentUser.organisationId());
        m.setType(Movement.Type.ORG_TRANSFER);
        m.setFromBranchId(in.fromBranchId());
        m.setOrgTransferId(in.orgTransferId());
        m.setToOrganisationName(in.receiverName());
        m.setReference(text(in.transferNumber(), 100, "The reference", "REFERENCE_TOO_LONG"));
        m.setCarrier(text(in.carrier(), 200, "The carrier", "CARRIER_TOO_LONG"));
        m.setVehicleRegistration(text(in.vehicleRegistration(), 40, "The vehicle registration", "VEHICLE_TOO_LONG"));
        m.setWaybillNumber(text(in.waybillNumber(), 100, "The waybill number", "WAYBILL_TOO_LONG"));
        BigDecimal total = found.values().stream().map(a -> a.cost() == null ? BigDecimal.ZERO : a.cost()).reduce(BigDecimal.ZERO, BigDecimal::add);
        m.setTotalValue(total);
        m.setCurrency(found.values().stream().map(AssetPort.AssetInfo::currency).filter(Objects::nonNull).findFirst().orElse("GHS"));
        m.setRequestedByMembershipId(CurrentUser.membershipId());
        m.setRequestedAt(now);
        m.setApprovedAt(now);
        m.setDispatchedAt(now);
        m.setExpectedOn(MovementRules.expectedOn(in.expectedOn(), today, expectedDays(in.fromBranchId(), null)));
        m.setNumber(MovementRules.number(today.getYear(), counters.next(m.getOrganisationId(), MovementRules.counterName(today.getYear()))));
        m.setStatus(Movement.Status.IN_TRANSIT);
        m.ensureId();
        cs.save(m);
        List<MovementItem> items = new ArrayList<>();
        for (ScannedItem s : scanned.values()) {
            AssetPort.AssetInfo a = found.get(s.assetId());
            MovementItem item = new MovementItem();
            item.setOrganisationId(m.getOrganisationId());
            item.setMovementId(m.getId());
            item.setAssetId(a.id());
            item.setFromLocationId(a.locationId());
            item.setPriorStatus(a.status().name());
            item.setValue(a.cost());
            item.setStatus(MovementItem.Status.DISPATCHED);
            item.setDispatchedAt(now);
            item.setConditionAtDispatch(name(s.condition() != null ? s.condition() : a.condition()));
            cs.save(item);
            items.add(item);
        }
        try {
            cs.flush();
        } catch (jakarta.persistence.PersistenceException | org.springframework.dao.DataIntegrityViolationException e) {
            // another movement took one of these assets at the same moment (the unique index on held items)
            throw held(List.copyOf(scanned.keySet()));
        }
        step(m, "REQUESTED", null, null, Map.of("transfer", in.transferNumber()));
        step(m, "APPROVED", null, null, Map.of("automatic", true, "transfer", in.transferNumber()));
        for (MovementItem item : items) {
            ScannedItem s = scanned.get(item.getAssetId());
            Map<String, Object> data = ledgerData(m, s.note());
            data.put("transfer", in.transferNumber());
            assets.apply(item.getAssetId(), AssetEventType.MOVEMENT_DISPATCHED, Asset.Status.IN_TRANSIT, s.condition(), data);
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("assets", items.size());
        data.put("expectedOn", m.getExpectedOn().toString());
        data.put("transfer", in.transferNumber());
        step(m, "DISPATCHED", in.latitude(), in.longitude(), data);
        cs.flush();
        return new TransferMovement(m.getId(), m.getNumber());
    }

    /**
     * Settles the hand-over movement from the receiver's scan in, in the transfer's completion (bound to the sender):
     * a received asset's line closes (the completion then marks the asset transferred out); a short one becomes MISSING
     * with a SHORT difference on the exceptions list, until resolved here (found, claimed or written off); a refused one
     * comes back to its branch with the status it had. Lines already settled are left as they are, so a repeat changes
     * nothing. The movement completes, or stays RECEIVED while a shortage is open.
     */
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY, noRollbackFor = ApiError.class)
    public void settleTransfer(UUID movementId, List<TransferLine> lines) {
        Movement m = cs.getEm().find(Movement.class, movementId, LockModeType.PESSIMISTIC_WRITE);
        if (m == null || m.getDeletedAt() != null || m.getType() != Movement.Type.ORG_TRANSFER) throw notFound(movementId);
        if (m.getStatus() != Movement.Status.IN_TRANSIT) return;
        List<MovementItem> items = items(m.getId());
        Map<UUID, MovementItem> byAsset = new HashMap<>();
        items.forEach(i -> byAsset.put(i.getAssetId(), i));
        OffsetDateTime at = AppTime.now();
        int received = 0, shortCount = 0, refused = 0;
        for (TransferLine line : lines) {
            MovementItem item = byAsset.get(line.assetId());
            if (item == null || item.getStatus() != MovementItem.Status.DISPATCHED) continue;
            String note = text(line.note(), 1000, "The note", "NOTE_TOO_LONG");
            Map<String, Object> data = ledgerData(m, note);
            data.put("transfer", m.getReference());
            switch (line.outcome()) {
                case RECEIVED -> {
                    item.setStatus(MovementItem.Status.RECEIVED);
                    item.setReceivedAt(at);
                    item.setHeld(false);
                    received++;
                }
                case SHORT -> {
                    assets.apply(item.getAssetId(), AssetEventType.REPORTED_SHORT, Asset.Status.MISSING, null, data);
                    item.setStatus(MovementItem.Status.SHORT);
                    item.setDifference(MovementItem.Difference.SHORT);
                    item.setDifferenceNote(note == null ? "Missing in transit" : note);
                    item.setReportedAt(at);
                    shortCount++;
                }
                case REFUSED -> {
                    // back at its branch as before (its room may have closed since: the branch alone)
                    data.put("refused", true);
                    assets.place(item.getAssetId(), m.getFromBranchId(), null, Asset.Status.valueOf(item.getPriorStatus()),
                            line.condition(), AssetEventType.MOVEMENT_RECEIVED, data);
                    item.setStatus(MovementItem.Status.RECEIVED);
                    item.setReceivedAt(at);
                    item.setHeld(false);
                    refused++;
                }
            }
            if (line.condition() != null) item.setConditionAtReceipt(line.condition().name());
            cs.save(item);
        }
        step(m, "RECEIVED", null, null, Map.of("received", received, "short", shortCount, "refused", refused,
                "transfer", m.getReference() == null ? "" : m.getReference()));
        settle(m, items, at);
    }

    // ---- for other modules

    /** The movements an asset has been on, newest first; for its passport (the asset was already found within reach). */
    public List<MovementSummaryView> forAsset(UUID assetId) {
        List<UUID> ids = MovementItem.query(cs.getEm()).where(MovementItem._assetId, assetId).andWhereIsNull(MovementItem._deletedAt)
                .list().stream().map(MovementItem::getMovementId).distinct().toList();
        if (ids.isEmpty()) return List.of();
        List<Movement> movements = Movement.query(cs.getEm()).whereIn(Movement._id, ids).andWhereIsNull(Movement._deletedAt).list()
                .stream().sorted(Comparator.comparing(Movement::getRequestedAt).reversed()).toList();
        return summaries(movements);
    }

    /** Where an away asset is: the movement it is on, its kind, and where it is going (a branch or a third party). */
    public record Away(UUID movementId, String number, Movement.Type type, Movement.Status status, String destination) {
    }

    /**
     * The movements these assets were on (dispatched, not yet received, resolved or completed) at that moment, or now
     * ({@code at} null). For the inventory's "Where now"; no reach check (the caller lists assets it reached).
     */
    public Map<UUID, Away> awayAt(Collection<UUID> assetIds, OffsetDateTime at) {
        Map<UUID, Away> out = new HashMap<>();
        if (assetIds == null || assetIds.isEmpty()) return out;
        OffsetDateTime moment = at == null ? AppTime.now() : at;
        List<Object[]> rows = cs.sql("""
                        SELECT i.asset_id, m.id FROM movement_item i JOIN movement m ON m.organisation_id = i.organisation_id AND m.id = i.movement_id
                        WHERE i.asset_id IN (:assets) AND i.deleted_at IS NULL AND m.deleted_at IS NULL
                          AND i.dispatched_at <= :at AND (i.received_at IS NULL OR i.received_at > :at)
                          AND (i.resolved_at IS NULL OR i.resolved_at > :at) AND (m.completed_at IS NULL OR m.completed_at > :at)""")
                .param("assets", List.copyOf(assetIds))
                .param("at", moment)
                .list(r -> new Object[]{r.get(0), r.get(1)});
        if (rows.isEmpty()) return out;
        Map<UUID, Movement> movements = new HashMap<>();
        Movement.query(cs.getEm()).whereIn(Movement._id, rows.stream().map(r -> (UUID) r[1]).distinct().toList()).list()
                .forEach(m -> movements.put(m.getId(), m));
        Names names = names(List.copyOf(movements.values()));
        for (Object[] r : rows) {
            Movement m = movements.get((UUID) r[1]);
            if (m == null) continue;
            String destination = m.getThirdPartyId() != null ? names.thirdParties().get(m.getThirdPartyId())
                    : m.getToOrganisationName() != null ? m.getToOrganisationName() : names.branches().get(m.getToBranchId());
            out.put((UUID) r[0], new Away(m.getId(), m.getNumber(), m.getType(), m.getStatus(), destination));
        }
        return out;
    }

    /** Whether the signed-in person can see the movement (404 otherwise); for media attached to it. */
    public boolean canSee(UUID id) {
        try {
            visible(id);
            return true;
        } catch (ApiError e) {
            if (e.getStatus() == HttpStatus.NOT_FOUND) return false;
            throw e;
        }
    }

    // ---- helpers: finding and locking

    /** The movement, within reach (its origin or destination branch, and a sector of one of its assets); 404 otherwise. */
    Movement visible(UUID id) {
        Movement m = cs.findById(Movement.class, id).filter(x -> x.getDeletedAt() == null).orElseThrow(() -> notFound(id));
        if (!reaches(m)) throw notFound(id);
        SectorScope sectors = access.sectorScope();
        if (!sectors.all()) {
            boolean any = assets.read(items(m.getId()).stream().map(MovementItem::getAssetId).toList()).values().stream()
                    .anyMatch(a -> sectors.reaches(a.sectorCode()));
            if (!any) throw notFound(id);
        }
        return m;
    }

    private boolean reaches(Movement m) {
        BranchScope scope = access.scope();
        if (scope.all()) return true;
        for (UUID b : new UUID[]{m.getFromBranchId(), m.getToBranchId()}) {
            if (b == null) continue;
            Branch branch = cs.findById(Branch.class, b).orElse(null);
            if (branch != null && scope.reaches(branch.getPath())) return true;
        }
        return false;
    }

    /** Visible, then locked for the change, with the version checked. */
    private Movement lockVisible(UUID id, Long version) {
        Movement m = visible(id);
        cs.getEm().lock(m, LockModeType.PESSIMISTIC_WRITE);
        cs.getEm().refresh(m);
        if (version == null) throw bad("Send the version you read.", "VERSION_REQUIRED");
        if (version != m.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "Someone else changed this movement. Reload it and try again.", "VERSION_CONFLICT");
        }
        requireFullReach(m);
        return m;
    }

    private Movement lockActionable(UUID id, Long version, Action action) {
        Movement m = lockVisible(id, version);
        MovementRules.check(action, m.getType(), m.getStatus());
        return m;
    }

    /** Acting on a movement needs every one of its assets within the person's sectors. */
    private void requireFullReach(Movement m) {
        SectorScope sectors = access.sectorScope();
        if (sectors.all()) return;
        boolean all = assets.read(items(m.getId()).stream().map(MovementItem::getAssetId).toList()).values().stream()
                .allMatch(a -> sectors.reaches(a.sectorCode()));
        if (!all) {
            throw new ApiError(HttpStatus.FORBIDDEN, "This movement carries assets of sectors you do not manage.", "MOVEMENT_OUT_OF_SCOPE");
        }
    }

    /** Approving and dispatching are done where the assets leave from: the origin branch, within reach (404 otherwise). */
    private void requireOrigin(Movement m) {
        BranchScope scope = access.scope();
        if (scope.all()) return;
        Branch branch = cs.findById(Branch.class, m.getFromBranchId()).orElse(null);
        if (branch == null || !scope.reaches(branch.getPath())) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Only the sending branch can do this.", "NOT_SENDING_BRANCH");
        }
    }

    /** The branches at both ends: who could approve is worked out from them (a requester alone may then approve). */
    private static List<UUID> ends(Movement m) {
        List<UUID> out = new ArrayList<>();
        out.add(m.getFromBranchId());
        if (m.getToBranchId() != null && !m.getToBranchId().equals(m.getFromBranchId())) out.add(m.getToBranchId());
        return out;
    }

    /** The sectors of the movement's assets. */
    private List<String> sectorsOf(Movement m) {
        return assets.read(items(m.getId()).stream().map(MovementItem::getAssetId).toList()).values().stream()
                .map(AssetPort.AssetInfo::sectorCode).filter(Objects::nonNull).distinct().toList();
    }

    /** Lets every asset of the movement go. */
    private void release(Movement m) {
        for (MovementItem item : items(m.getId())) {
            if (item.isHeld()) {
                item.setHeld(false);
                cs.save(item);
            }
        }
    }

    /** Receiving and reporting are done where the assets arrive: the destination branch (the origin, back from a third party). */
    private void requireReceiver(Movement m) {
        UUID at = m.getType() == Movement.Type.THIRD_PARTY || m.getToBranchId() == null ? m.getFromBranchId() : m.getToBranchId();
        BranchScope scope = access.scope();
        if (scope.all()) return;
        Branch branch = cs.findById(Branch.class, at).orElse(null);
        if (branch == null || !scope.reaches(branch.getPath())) {
            throw new ApiError(HttpStatus.FORBIDDEN, "Only the receiving branch can receive this movement.", "NOT_RECEIVING_BRANCH");
        }
    }

    private List<MovementItem> items(UUID movementId) {
        return MovementItem.query(cs.getEm())
                .where(MovementItem._movementId, movementId)
                .andWhereIsNull(MovementItem._deletedAt)
                .orderByAsc(MovementItem._createdAt).thenByAsc(MovementItem._id)
                .list();
    }

    /** Each scanned asset once, and each one of the movement's; 400 otherwise. */
    private static Map<UUID, ScannedItem> scannedByAsset(List<ScannedItem> scanned, List<MovementItem> items) {
        Map<UUID, ScannedItem> out = new LinkedHashMap<>();
        if (scanned == null) return out;
        Set<UUID> known = new HashSet<>();
        items.forEach(i -> known.add(i.getAssetId()));
        List<UUID> foreign = new ArrayList<>();
        for (ScannedItem s : scanned) {
            if (s == null || s.assetId() == null) throw bad("Give each scanned asset.", "ITEMS_INVALID");
            if (!known.contains(s.assetId())) foreign.add(s.assetId());
            if (out.put(s.assetId(), s) != null) throw bad("Each asset once.", "ITEMS_INVALID");
            text(s.note(), 1000, "The note", "NOTE_TOO_LONG");
        }
        if (!foreign.isEmpty()) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Some scanned assets are not in this movement.", "ITEM_NOT_IN_MOVEMENT",
                    Map.of("assetIds", foreign));
        }
        return out;
    }

    /** After a receipt, a difference or a resolution: when the last item is settled, the movement's status follows. */
    private void settle(Movement m, List<MovementItem> items, OffsetDateTime at) {
        Movement.Status next = MovementRules.afterReceipt(m.getStatus(), items);
        if (next != m.getStatus()) {
            if (m.getReceivedAt() == null) m.setReceivedAt(at);
            m.setStatus(next);
            if (next == Movement.Status.COMPLETED) {
                m.setCompletedAt(at);
                step(m, "COMPLETED", null, null, Map.of("automatic", true));
            }
        }
        touch(m);
    }

    // ---- helpers: places

    private static boolean movable(Asset.Status status) {
        return status == Asset.Status.IN_USE || status == Asset.Status.IN_STORE || status == Asset.Status.UNDER_REPAIR;
    }

    /** An asset leaving for disposal is taken back from its custodian first: its exit needs that. */
    private static void requireNoCustodian(Collection<AssetPort.AssetInfo> infos) {
        List<UUID> held = infos.stream().filter(a -> a.custodianMembershipId() != null).map(AssetPort.AssetInfo::id).toList();
        if (!held.isEmpty()) {
            throw new ApiError(HttpStatus.CONFLICT, "Take these assets back from their custodians before they leave for disposal.",
                    "ASSET_IN_CUSTODY", Map.of("assetIds", held));
        }
    }

    private static ApiError held(List<UUID> ids) {
        return new ApiError(HttpStatus.CONFLICT, "Some assets are already in an open movement.", "ASSET_HELD", Map.of("assetIds", ids));
    }

    /** A destination branch: any open branch of the organisation (the sender need not reach it). */
    private Branch requireDestination(UUID branchId) {
        Branch to = cs.findById(Branch.class, branchId).filter(b -> b.getDeletedAt() == null)
                .orElseThrow(() -> new ApiError(HttpStatus.NOT_FOUND, "Branch not found with id: " + branchId, "BRANCH_NOT_FOUND"));
        if (to.getStatus() != Branch.Status.ACTIVE) {
            throw new ApiError(HttpStatus.CONFLICT, "A closed branch receives no movements.", "BRANCH_CLOSED");
        }
        return to;
    }

    private void requireOpenLocation(UUID locationId, UUID branchId) {
        LocationService.LocationRef l = locations.requireUnderBranch(locationId, branchId);
        if (!l.active()) throw new ApiError(HttpStatus.CONFLICT, "That location is closed.", "LOCATION_CLOSED");
    }

    /** Where received assets go: the location given (in the receiving branch), else the movement's. */
    private UUID receiptLocation(Movement m, UUID given) {
        UUID branch = MovementRules.returnsHome(m.getType()) ? m.getFromBranchId() : m.getToBranchId();
        if (given != null) {
            requireOpenLocation(given, branch);
            return given;
        }
        return m.getToLocationId();
    }

    /** The route's expected days, else the organisation's default, else {@value MovementRules#DEFAULT_EXPECTED_DAYS}. */
    int expectedDays(UUID from, UUID to) {
        if (to != null) {
            Optional<MovementRouteSetting> route = MovementRouteSetting.query(cs.getEm())
                    .where(MovementRouteSetting._fromBranchId, from)
                    .andWhere(MovementRouteSetting._toBranchId, to)
                    .andWhereIsNull(MovementRouteSetting._deletedAt)
                    .list().stream().findFirst();
            if (route.isPresent()) return route.get().getExpectedDays();
        }
        return MovementRouteSetting.query(cs.getEm())
                .whereIsNull(MovementRouteSetting._fromBranchId)
                .andWhereIsNull(MovementRouteSetting._deletedAt)
                .list().stream().findFirst().map(MovementRouteSetting::getExpectedDays)
                .orElse(MovementRules.DEFAULT_EXPECTED_DAYS);
    }

    // ---- helpers: writing

    private void touch(Movement m) {
        cs.save(m);
        cs.flush();
    }

    void step(Movement m, String step, Double latitude, Double longitude, Map<String, Object> data) {
        MovementStep s = new MovementStep();
        s.setOrganisationId(m.getOrganisationId());
        s.setMovementId(m.getId());
        s.setStep(step);
        s.setOccurredAt(AppTime.now());
        s.setActorEmail(Auditor.current());
        s.setLatitude(latitude);
        s.setLongitude(longitude);
        s.setData(JSON.writeValueAsString(data == null ? Map.of() : data));
        cs.save(s);
        for (MovementListener l : listeners) l.onStep(m, step, data == null ? Map.of() : data);
    }

    /** What the asset's event records about the movement. */
    private static Map<String, Object> ledgerData(Movement m, String note) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("movementId", m.getId().toString());
        data.put("movementNumber", m.getNumber());
        String n = JavaUtils.trimToNull(note);
        if (n != null) data.put("note", n);
        return data;
    }

    private static Map<String, Object> note(String note) {
        String n = JavaUtils.trimToNull(note);
        return n == null ? Map.of() : Map.of("note", n);
    }

    static void checkPlace(Double latitude, Double longitude) {
        if (latitude == null && longitude == null) return;
        if (latitude == null || longitude == null || latitude < -90 || latitude > 90 || longitude < -180 || longitude > 180
                || latitude.isNaN() || longitude.isNaN()) {
            throw bad("Send both the latitude and the longitude, within range.", "GPS_INVALID");
        }
    }

    static String text(String input, int max, String what, String code) {
        return ThirdPartyRules.text(input, max, what, code);
    }

    private static String name(Enum<?> e) {
        return e == null ? null : e.name();
    }

    static LocalDate today() {
        return AppTime.now().toLocalDate();
    }

    private static ApiError bad(String message, String code) {
        return new ApiError(HttpStatus.BAD_REQUEST, message, code);
    }

    private static ApiError notFound(UUID id) {
        return new ApiError(HttpStatus.NOT_FOUND, "Movement not found with id: " + id, "MOVEMENT_NOT_FOUND");
    }

    // ---- views

    List<MovementSummaryView> summaries(List<Movement> movements) {
        return summaries(movements, null);
    }

    /** With a sector chosen (the switcher), each row counts that sector's assets and their value only. */
    List<MovementSummaryView> summaries(List<Movement> movements, String sector) {
        if (movements.isEmpty()) return List.of();
        List<UUID> ids = movements.stream().map(Movement::getId).toList();
        List<MovementItem> all = MovementItem.query(cs.getEm()).whereIn(MovementItem._movementId, ids)
                .andWhereIsNull(MovementItem._deletedAt).list();
        Map<UUID, AssetPort.AssetInfo> info = assets.read(all.stream().map(MovementItem::getAssetId).toList());
        List<MovementItem> seen = visibleItems(all, sector, info);
        Map<UUID, int[]> counts = new HashMap<>();
        Map<UUID, BigDecimal> values = new HashMap<>();
        Map<UUID, String> currencies = new HashMap<>();
        info.forEach((id, a) -> currencies.put(id, a.currency()));
        Map<UUID, Movement> byId = new HashMap<>();
        movements.forEach(m -> byId.put(m.getId(), m));
        Map<UUID, Map<String, BigDecimal>> byCurrency = new HashMap<>();
        for (MovementItem i : seen) {
            int[] c = counts.computeIfAbsent(i.getMovementId(), k -> new int[2]);
            c[0]++;
            if (i.isException()) c[1]++;
            if (i.getValue() != null) {
                values.merge(i.getMovementId(), i.getValue(), BigDecimal::add);
                Movement m = byId.get(i.getMovementId());
                String cur = Objects.requireNonNullElse(currencies.get(i.getAssetId()), m == null ? "GHS" : m.getCurrency());
                byCurrency.computeIfAbsent(i.getMovementId(), k -> new TreeMap<>()).merge(cur, i.getValue(), BigDecimal::add);
            }
        }
        boolean limited = !access.sectorScope().all() || sector != null;
        Names names = names(movements);
        return movements.stream().map(m -> summary(m, counts.getOrDefault(m.getId(), new int[2]),
                limited ? values.getOrDefault(m.getId(), BigDecimal.ZERO) : m.getTotalValue(),
                byCurrency.getOrDefault(m.getId(), new TreeMap<>()), names)).toList();
    }

    /** The items of the person's sectors (all of them for a member not limited to some sectors). */
    private List<MovementItem> visibleItems(List<MovementItem> items, String sector) {
        SectorScope sectors = access.sectorScope();
        if ((sectors.all() && sector == null) || items.isEmpty()) return items;
        return visibleItems(items, sector, assets.read(items.stream().map(MovementItem::getAssetId).toList()));
    }

    /** {@link #visibleItems(List, String)} with the assets already read. */
    private List<MovementItem> visibleItems(List<MovementItem> items, String sector, Map<UUID, AssetPort.AssetInfo> info) {
        SectorScope sectors = access.sectorScope();
        if ((sectors.all() && sector == null) || items.isEmpty()) return items;
        return items.stream().filter(i -> Optional.ofNullable(info.get(i.getAssetId()))
                .map(a -> sectors.reaches(a.sectorCode()) && (sector == null || sector.equals(a.sectorCode()))).orElse(false)).toList();
    }

    /**
     * A member limited to some sectors sees the counts and value of their own assets only; {@code value} is the
     * movement's total for everyone else (its assets' values added as one, whatever their currency);
     * {@code byCurrency} keeps the currencies apart.
     */
    private MovementSummaryView summary(Movement m, int[] counts, BigDecimal value, Map<String, BigDecimal> byCurrency, Names names) {
        LocalDate today = today();
        OffsetDateTime until = m.getReceivedAt() != null ? m.getReceivedAt()
                : m.getCompletedAt() != null ? m.getCompletedAt() : AppTime.now();
        return new MovementSummaryView(m.getId(), m.getNumber(), m.getType(), m.getStatus(), m.getFromBranchId(),
                names.branches().get(m.getFromBranchId()), m.getToBranchId(), names.branches().get(m.getToBranchId()),
                m.getToLocationId(), m.getThirdPartyId(), names.thirdParties().get(m.getThirdPartyId()), m.getPurpose(),
                m.getReference(), m.getExpectedOn(), MovementRules.overdue(m.getStatus(), m.getExpectedOn(), today),
                MovementRules.daysAway(m.getDispatchedAt(), until), value, m.getCurrency(), counts[0], counts[1],
                m.getRequestedAt(), m.getDispatchedAt(), m.getVersion(), m.getOrgTransferId(), m.getToOrganisationName(), byCurrency);
    }

    MovementView view(Movement m) {
        List<MovementItem> items = items(m.getId());
        Map<UUID, AssetPort.AssetInfo> info = assets.read(items.stream().map(MovementItem::getAssetId).toList());
        SectorScope sectors = access.sectorScope();
        List<MovementItem> seen = sectors.all() ? items : items.stream()
                .filter(i -> Optional.ofNullable(info.get(i.getAssetId())).map(a -> sectors.reaches(a.sectorCode())).orElse(false))
                .toList();
        int exceptions = (int) seen.stream().filter(MovementItem::isException).count();
        BigDecimal value = sectors.all() ? m.getTotalValue() : seen.stream().map(MovementItem::getValue).filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        Map<String, BigDecimal> byCurrency = new TreeMap<>();
        for (MovementItem i : seen) {
            if (i.getValue() == null) continue;
            AssetPort.AssetInfo a = info.get(i.getAssetId());
            byCurrency.merge(a == null || a.currency() == null ? m.getCurrency() : a.currency(), i.getValue(), BigDecimal::add);
        }
        MovementSummaryView summary = summary(m, new int[]{seen.size(), exceptions}, value, byCurrency, names(List.of(m)));
        Map<UUID, UUID> photos = firstPhotos(seen.stream().map(MovementItem::getAssetId).toList());
        List<ItemView> itemViews = seen.stream()
                .map(i -> {
                    AssetPort.AssetInfo a = info.get(i.getAssetId());
                    return new ItemView(i.getId(), i.getAssetId(), a == null ? null : a.code(), a == null ? null : a.name(),
                            a == null ? null : a.categoryName(), a == null ? null : a.sectorCode(), photos.get(i.getAssetId()),
                            i.getValue(), i.getStatus(),
                            i.getConditionAtDispatch(), i.getConditionAtReceipt(), i.getDispatchedAt(), i.getReceivedAt(),
                            i.getDifference(), i.getDifferenceNote(), i.getResolution(), i.getResolutionNote(), i.getResolvedAt(),
                            i.getResolvedBy(), a == null || a.currency() == null ? m.getCurrency() : a.currency());
                }).toList();
        List<StepView> timeline = MovementStep.query(cs.getEm())
                .where(MovementStep._movementId, m.getId())
                .orderByAsc(MovementStep._occurredAt).thenByAsc(MovementStep._id)
                .list().stream().map(s -> new StepView(s.getId(), s.getStep(), s.getOccurredAt(), s.getActorEmail(),
                        s.getLatitude(), s.getLongitude(), readMap(s.getData()))).toList();
        String dispatchedBy = timeline.stream().filter(s -> "DISPATCHED".equals(s.step())).map(StepView::actorEmail)
                .reduce((a, b) -> b).orElse(null);
        String receivedBy = timeline.stream().filter(s -> "RECEIVED".equals(s.step()) || "RETURNED".equals(s.step()))
                .map(StepView::actorEmail).reduce((a, b) -> b).orElse(null);
        return new MovementView(summary, m.getNotes(), m.getAgreedCharges(), m.getCarrier(), m.getVehicleRegistration(),
                m.getWaybillNumber(), m.getRequestedByMembershipId(), m.getCreatedBy(), dispatchedBy, receivedBy, m.getApprovedAt(),
                m.getReceivedAt(),
                m.getCompletedAt(), m.getCancelledAt(), m.getCancelReason(), m.getRecalledAt(),
                m.getStatus() == Movement.Status.REQUESTED, approvals.state(ApprovalRule.Subject.MOVEMENT, m.getId()), itemViews,
                timeline);
    }

    /** Each asset's first photo (oldest), read from the media module's records (no reach check: the movement was). */
    private Map<UUID, UUID> firstPhotos(List<UUID> assetIds) {
        Map<UUID, UUID> out = new HashMap<>();
        if (assetIds.isEmpty()) return out;
        com.pointregister.media.domain.Media.query(cs.getEm())
                .where(com.pointregister.media.domain.Media._targetType, "asset")
                .andWhereIn(com.pointregister.media.domain.Media._targetId, assetIds)
                .andWhere(com.pointregister.media.domain.Media._kind, com.pointregister.media.domain.Media.Kind.PHOTO)
                .andWhereIsNull(com.pointregister.media.domain.Media._deletedAt)
                .orderByAsc(com.pointregister.media.domain.Media._createdAt)
                .list().forEach(md -> out.putIfAbsent(md.getTargetId(), md.getId()));
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> readMap(String json) {
        try {
            return json == null ? Map.of() : JSON.readValue(json, Map.class);
        } catch (tools.jackson.core.JacksonException e) {
            return Map.of();
        }
    }

    record Names(Map<UUID, String> branches, Map<UUID, String> thirdParties) {
    }

    Names names(List<Movement> movements) {
        Set<UUID> branchIds = new HashSet<>();
        Set<UUID> partyIds = new HashSet<>();
        for (Movement m : movements) {
            branchIds.add(m.getFromBranchId());
            if (m.getToBranchId() != null) branchIds.add(m.getToBranchId());
            if (m.getThirdPartyId() != null) partyIds.add(m.getThirdPartyId());
        }
        Map<UUID, String> b = new HashMap<>();
        if (!branchIds.isEmpty()) {
            Branch.query(cs.getEm()).whereIn(Branch._id, branchIds).list().forEach(x -> b.put(x.getId(), x.getName()));
        }
        Map<UUID, String> t = new HashMap<>();
        if (!partyIds.isEmpty()) {
            ThirdParty.query(cs.getEm()).whereIn(ThirdParty._id, partyIds).list().forEach(x -> t.put(x.getId(), x.getName()));
        }
        return new Names(b, t);
    }
}
