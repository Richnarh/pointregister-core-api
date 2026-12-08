package com.pointregister.business.application;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.application.CustodyService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.business.domain.EquipmentRequest;
import com.pointregister.business.domain.RequestIssue;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Row;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * EQUIPMENT_REQUESTS: a member asks for equipment (what, how many, by when, why); an approver approves or declines it,
 * may record that it was ordered, and issues assets from the store to the requester (through custody), which fulfils
 * it once as many were issued as asked for. A member who may only ask sees their own requests; an approver sees those
 * of the branches and sectors in reach.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class RequestService {
    static final String FEATURE = "EQUIPMENT_REQUESTS";
    private static final String NAME = "Equipment requests";
    public static final String APPROVE = "REQUEST_APPROVE";
    private static final int MAX_CANDIDATES = 50;

    private final CrudService cs;
    private final BusinessScope scope;
    private final BranchService branches;
    private final AssetService assets;
    private final CustodyService custody;
    private final OrgCounters counters;

    public RequestService(CrudService cs, BusinessScope scope, BranchService branches, AssetService assets, CustodyService custody,
                          OrgCounters counters) {
        this.cs = cs;
        this.scope = scope;
        this.branches = branches;
        this.assets = assets;
        this.custody = custody;
        this.counters = counters;
    }

    // ---- views and requests

    /** {@code branchId} defaults to the requester's home branch. */
    public record RequestIn(UUID branchId, UUID categoryId, String item, Integer quantity, String reason, LocalDate neededBy,
                            EquipmentRequest.Priority priority) {
    }

    /** Approving, declining (a note is needed) or cancelling a request. */
    public record Decision(Long version, String note) {
    }

    /** {@code orderedOn} defaults to today; {@code expectedOn} on or after it. */
    public record OrderIn(Long version, LocalDate orderedOn, LocalDate expectedOn, String note) {
    }

    /** Assets from the store handed to the requester; {@code condition} and {@code note} go on the custody record. */
    public record IssueIn(Long version, List<UUID> assetIds, Asset.Condition condition, String note) {
    }

    /** {@code withRequester}: the requester still holds it. */
    public record IssueView(UUID assetId, String assetCode, String assetName, UUID custodyId, OffsetDateTime issuedAt, boolean withRequester) {
    }

    /**
     * {@code issued}: assets issued so far; {@code overdue}: still open after {@code neededBy}. {@code issues}: in the
     * detail only (null in lists).
     */
    public record RequestView(UUID id, String number, UUID requesterMembershipId, String requesterName, UUID branchId, String branchName,
                              UUID categoryId, String categoryName, String sectorCode, String item, int quantity, int issued, String reason,
                              LocalDate neededBy, EquipmentRequest.Priority priority, EquipmentRequest.Status status, boolean overdue,
                              UUID decidedByMembershipId, String decidedByName, OffsetDateTime decidedAt, String decisionNote,
                              LocalDate orderedOn, LocalDate expectedOn, OffsetDateTime fulfilledAt, OffsetDateTime cancelledAt,
                              String createdBy, OffsetDateTime createdAt, long version, boolean mine, List<IssueView> issues) {
    }

    /**
     * Of every status (the other filters kept): {@code byStatus}, {@code open} (submitted, approved or ordered),
     * {@code overdue}, {@code averageDaysToFulfil} (from asking to the last asset issued; null of none).
     */
    public record Requests(int count, Map<EquipmentRequest.Status, Integer> byStatus, int open, int overdue, BigDecimal averageDaysToFulfil,
                           boolean truncated, List<RequestView> list) {
    }

    public record Candidate(UUID assetId, String code, String name, UUID categoryId, String categoryName, UUID branchId, String branchName,
                            Asset.Condition condition, BigDecimal acquisitionCost, String currency, long version) {
    }

    // ---- reading

    /**
     * {@code GET /business/requests}: newest first. {@code mine}: only the signed-in member's (always so without
     * REQUEST_APPROVE). {@code overdue}: only open ones past their day.
     */
    public Requests list(EquipmentRequest.Status status, UUID branchId, String sector, boolean mine, boolean overdue, String q) {
        scope.require(FEATURE, NAME);
        Map<String, Object> p = new HashMap<>();
        String where = visible(branchId, sector, mine, p);
        String text = BusinessRules.text(q, 100);
        if (text != null) {
            where += " AND (q.number ILIKE :q OR q.item ILIKE :q)";
            p.put("q", "%" + text.replace("%", "").replace("_", "") + "%");
        }
        LocalDate today = AppTime.today();
        p.put("today", today);
        Map<EquipmentRequest.Status, Integer> byStatus = new EnumMap<>(EquipmentRequest.Status.class);
        for (EquipmentRequest.Status s : EquipmentRequest.Status.values()) byStatus.put(s, 0);
        int[] totals = new int[2];
        long[] fulfil = new long[2];
        cs.sql("SELECT q.status, count(*), count(*) FILTER (WHERE q.status IN ('SUBMITTED', 'APPROVED', 'ORDERED') AND q.needed_by < :today),"
                        + " COALESCE(sum(CASE WHEN q.status = 'FULFILLED' THEN (q.fulfilled_at::date - q.created_at::date) END), 0),"
                        + " count(*) FILTER (WHERE q.status = 'FULFILLED' AND q.fulfilled_at IS NOT NULL)"
                        + " FROM biz_request q LEFT JOIN asset_category c ON c.id = q.category_id WHERE q.deleted_at IS NULL" + where
                        + " GROUP BY q.status")
                .params(p).list(r -> {
                    EquipmentRequest.Status s = EquipmentRequest.Status.valueOf(r.getString(0));
                    byStatus.put(s, r.intValue(1));
                    totals[0] += r.intValue(1);
                    totals[1] += r.intValue(2);
                    fulfil[0] += r.longValue(3);
                    fulfil[1] += r.longValue(4);
                    return s;
                });
        int open = byStatus.get(EquipmentRequest.Status.SUBMITTED) + byStatus.get(EquipmentRequest.Status.APPROVED)
                + byStatus.get(EquipmentRequest.Status.ORDERED);
        String listWhere = where;
        if (status != null) {
            listWhere += " AND q.status = :status";
            p.put("status", status.name());
        }
        if (overdue) listWhere += " AND q.status IN ('SUBMITTED', 'APPROVED', 'ORDERED') AND q.needed_by < :today";
        List<RequestView> rows = views(listWhere, p, BusinessScope.MAX_ROWS + 1);
        boolean truncated = rows.size() > BusinessScope.MAX_ROWS;
        if (truncated) rows = rows.subList(0, BusinessScope.MAX_ROWS);
        return new Requests(totals[0], byStatus, open, totals[1], BusinessRules.average(fulfil[0], fulfil[1]), truncated, rows);
    }

    /** {@code GET /business/requests/{id}}: with the assets issued. */
    public RequestView get(UUID id) {
        scope.require(FEATURE, NAME);
        return detail(visible(id));
    }

    /**
     * {@code GET /business/requests/{id}/candidates}: assets in store, with nobody, in the request's branch and those
     * below (in reach), of its category and those below when it has one; {@code q} on code and name; at most 50.
     */
    public List<Candidate> candidates(UUID id, String q) {
        scope.require(FEATURE, NAME);
        EquipmentRequest r = visible(id);
        Map<String, Object> p = new HashMap<>();
        String where = scope.assets(r.getBranchId(), null, p);
        if (r.getCategoryId() != null) {
            where += " AND a.category_id IN (SELECT s.id FROM asset_category s JOIN asset_category top ON s.path <@ top.path"
                    + " WHERE top.id = :category AND s.deleted_at IS NULL)";
            p.put("category", r.getCategoryId());
        }
        String text = BusinessRules.text(q, 100);
        if (text != null) {
            where += " AND (a.code ILIKE :q OR a.name ILIKE :q OR a.tag_code ILIKE :q)";
            p.put("q", "%" + text.replace("%", "").replace("_", "") + "%");
        }
        return cs.sql("SELECT a.id, a.code, a.name, a.category_id, c.name, a.branch_id, b.name, a.current_condition, a.acquisition_cost, a.currency,"
                        + " a.version FROM asset a JOIN branch b ON b.id = a.branch_id LEFT JOIN asset_category c ON c.id = a.category_id"
                        + " WHERE a.deleted_at IS NULL AND a.status = 'IN_STORE' AND a.custodian_membership_id IS NULL" + where
                        + " ORDER BY a.code LIMIT " + MAX_CANDIDATES)
                .params(p).list(x -> new Candidate((UUID) x.get(0), x.getString(1), x.getString(2), (UUID) x.get(3), x.getString(4), (UUID) x.get(5),
                        x.getString(6), x.getString(7) == null ? null : Asset.Condition.valueOf(x.getString(7)), x.getBigDecimal(8), x.getString(9),
                        x.longValue(10)));
    }

    // ---- writing

    /**
     * {@code POST /business/requests}: the signed-in member asks. 400 {@code ITEM_REQUIRED}, {@code QUANTITY_INVALID},
     * {@code DATE_INVALID} (needed before today), {@code TEXT_TOO_LONG}; 404 {@code NOT_FOUND} (branch),
     * {@code CATEGORY_NOT_FOUND}.
     */
    @Transactional
    public RequestView create(RequestIn in) {
        scope.require(FEATURE, NAME);
        if (in == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say what you need.", "ITEM_REQUIRED");
        UUID me = BusinessScope.membership();
        if (me == null) throw new ApiError(HttpStatus.FORBIDDEN, "Sign in to ask for equipment.", "FORBIDDEN");
        UUID branchId = in.branchId() != null ? in.branchId()
                : cs.sql("SELECT home_branch_id FROM membership WHERE id = :id").param("id", me).scalar(UUID.class);
        branches.getReachable(branchId);
        UUID categoryId = category(in.categoryId());
        LocalDate today = AppTime.today();
        EquipmentRequest r = new EquipmentRequest();
        r.setItem(BusinessRules.required(in.item(), 200, "item you need", "ITEM_REQUIRED"));
        r.setQuantity(BusinessRules.quantity(in.quantity()));
        r.setReason(BusinessRules.text(in.reason(), 1000));
        r.setNeededBy(BusinessRules.notBefore(in.neededBy(), today, "today"));
        r.setPriority(in.priority() == null ? EquipmentRequest.Priority.NORMAL : in.priority());
        r.setStatus(EquipmentRequest.Status.SUBMITTED);
        r.setRequesterMembershipId(me);
        r.setBranchId(branchId);
        r.setCategoryId(categoryId);
        int year = today.getYear();
        r.setNumber(BusinessRules.number("ER", year, counters.next(CurrentUser.organisationId(), "biz_request-" + year)));
        cs.save(r);
        cs.getEm().flush();
        return detail(r);
    }

    /** {@code POST /business/requests/{id}/approve}. 409 {@code STATUS_INVALID}, {@code VERSION_CONFLICT}. */
    @Transactional
    public RequestView approve(UUID id, Decision in) {
        return decide(id, in, EquipmentRequest.Status.APPROVED, false);
    }

    /** {@code POST /business/requests/{id}/decline}: 400 {@code NOTE_REQUIRED}; as {@link #approve}. */
    @Transactional
    public RequestView decline(UUID id, Decision in) {
        return decide(id, in, EquipmentRequest.Status.DECLINED, true);
    }

    /**
     * {@code POST /business/requests/{id}/order}: the equipment was ordered. 400 {@code DATE_IN_FUTURE},
     * {@code DATE_INVALID}; 409 {@code STATUS_INVALID}.
     */
    @Transactional
    public RequestView order(UUID id, OrderIn in) {
        scope.require(FEATURE, NAME);
        EquipmentRequest r = visible(id);
        scope.lock(r, in == null ? null : in.version());
        BusinessRules.requireStep(r.getStatus(), EquipmentRequest.Status.ORDERED);
        LocalDate orderedOn = BusinessRules.notBefore(BusinessRules.past(in.orderedOn(), AppTime.today()),
                r.getCreatedAt() == null ? null : AppTime.day(r.getCreatedAt().toInstant()), "the request");
        r.setOrderedOn(orderedOn);
        r.setExpectedOn(BusinessRules.notBefore(in.expectedOn(), orderedOn, "the order"));
        String note = BusinessRules.text(in.note(), 1000);
        if (note != null) r.setDecisionNote(note);
        r.setStatus(EquipmentRequest.Status.ORDERED);
        cs.save(r);
        cs.getEm().flush();
        return detail(r);
    }

    /**
     * {@code POST /business/requests/{id}/cancel}: by the requester or an approver, while open; assets already issued
     * stay with the requester. 409 {@code STATUS_INVALID}.
     */
    @Transactional
    public RequestView cancel(UUID id, Decision in) {
        scope.require(FEATURE, NAME);
        EquipmentRequest r = visible(id);
        scope.lock(r, in == null ? null : in.version());
        BusinessRules.requireStep(r.getStatus(), EquipmentRequest.Status.CANCELLED);
        String note = BusinessRules.text(in.note(), 1000);
        if (note != null) r.setDecisionNote(note);
        r.setStatus(EquipmentRequest.Status.CANCELLED);
        r.setCancelledAt(AppTime.now());
        cs.save(r);
        cs.getEm().flush();
        return detail(r);
    }

    /**
     * {@code POST /business/requests/{id}/issue}: assigns each asset to the requester (custody); the request is
     * FULFILLED once as many were issued as asked for. 400 {@code ASSETS_REQUIRED}, {@code TOO_MANY_ASSETS}; 404
     * {@code ASSET_NOT_FOUND}; 409 {@code STATUS_INVALID} (not approved or ordered), {@code QUANTITY_EXCEEDED},
     * {@code ALREADY_ISSUED}, {@code ASSET_NOT_IN_STORE} (both with data {assetId, assetCode}), and custody's {@code ASSET_IN_CUSTODY}, {@code ASSET_NOT_AVAILABLE}, {@code ASSET_HELD},
     * {@code CUSTODIAN_INACTIVE}. All or nothing: every asset is checked first, and a refusal part way rolls back the
     * assets handed out before it.
     */
    @Transactional
    public RequestView issue(UUID id, IssueIn in) {
        scope.require(FEATURE, NAME);
        EquipmentRequest r = visible(id);
        scope.lockAndBump(r, in == null ? null : in.version());
        if (r.getStatus() != EquipmentRequest.Status.APPROVED && r.getStatus() != EquipmentRequest.Status.ORDERED) {
            throw new ApiError(HttpStatus.CONFLICT, "Assets are issued on an approved or ordered request.", "STATUS_INVALID");
        }
        List<UUID> ids = BusinessRules.assets(in.assetIds());
        String note = BusinessRules.text(in.note(), 1000);
        int issued = issuedCount(r.getId());
        if (issued + ids.size() > r.getQuantity()) {
            throw new ApiError(HttpStatus.CONFLICT, "This request is for " + r.getQuantity() + "; " + issued + " issued already.", "QUANTITY_EXCEEDED");
        }
        OffsetDateTime now = AppTime.now();
        // every asset is checked before any is handed out; a refusal from custody further on rolls the whole issue back
        Map<UUID, AssetService.AssetView> checked = new LinkedHashMap<>();
        for (UUID assetId : ids) {
            AssetService.AssetView a = assets.get(assetId);
            if (RequestIssue.query(cs.getEm()).where(RequestIssue._requestId, r.getId()).andWhere(RequestIssue._assetId, assetId)
                    .andWhereIsNull(RequestIssue._deletedAt).execute() != null) {
                throw new ApiError(HttpStatus.CONFLICT, a.code() + " was issued on this request already.", "ALREADY_ISSUED",
                        Map.of("assetId", assetId, "assetCode", a.code()));
            }
            if (a.status() != Asset.Status.IN_STORE) {
                throw new ApiError(HttpStatus.CONFLICT, a.code() + " is not in store.", "ASSET_NOT_IN_STORE",
                        Map.of("assetId", assetId, "assetCode", a.code()));
            }
            checked.put(assetId, a);
        }
        for (UUID assetId : ids) {
            AssetService.AssetView a = checked.get(assetId);
            CustodyService.Result done = custody.assign(assetId, new CustodyService.HandOut(a.version(), r.getRequesterMembershipId(), null,
                    in.condition(), note == null ? "Issued on request " + r.getNumber() : note, null));
            RequestIssue i = new RequestIssue();
            i.setRequestId(r.getId());
            i.setAssetId(assetId);
            i.setCustodyId(done.custody() == null ? null : done.custody().id());
            i.setIssuedAt(now);
            cs.save(i);
        }
        if (issued + ids.size() == r.getQuantity()) {
            BusinessRules.requireStep(r.getStatus(), EquipmentRequest.Status.FULFILLED);
            r.setStatus(EquipmentRequest.Status.FULFILLED);
            r.setFulfilledAt(now);
            cs.save(r);
        }
        cs.getEm().flush();
        return detail(r);
    }

    // ---- inside

    private RequestView decide(UUID id, Decision in, EquipmentRequest.Status to, boolean noteRequired) {
        scope.require(FEATURE, NAME);
        EquipmentRequest r = visible(id);
        scope.lock(r, in == null ? null : in.version());
        BusinessRules.requireStep(r.getStatus(), to);
        String note = noteRequired ? BusinessRules.required(in.note(), 1000, "reason", "NOTE_REQUIRED") : BusinessRules.text(in.note(), 1000);
        r.setStatus(to);
        r.setDecidedByMembershipId(BusinessScope.membership());
        r.setDecidedAt(AppTime.now());
        r.setDecisionNote(note);
        cs.save(r);
        cs.getEm().flush();
        return detail(r);
    }

    /**
     * The filter on {@code q} (joined to its category {@code c}): the branches and sectors in reach and the switchers;
     * only the member's own requests without REQUEST_APPROVE or with {@code mine}.
     */
    private String visible(UUID branchId, String sector, boolean mine, Map<String, Object> p) {
        String where = scope.on("q.branch_id", "c.sector_code", branchId, sector, p);
        if (mine || !scope.can(APPROVE)) {
            UUID me = BusinessScope.membership();
            if (me == null) return " AND false";
            p.put("me", me);
            where += " AND q.requester_membership_id = :me";
        }
        return where;
    }

    /** The request, if the member sees it; 404 {@code REQUEST_NOT_FOUND} otherwise. */
    private EquipmentRequest visible(UUID id) {
        EquipmentRequest r = id == null ? null
                : EquipmentRequest.query(cs.getEm()).where(EquipmentRequest._id, id).andWhereIsNull(EquipmentRequest._deletedAt).execute();
        if (r != null) {
            Map<String, Object> p = new HashMap<>();
            p.put("one", id);
            if (cs.sql("SELECT q.id FROM biz_request q LEFT JOIN asset_category c ON c.id = q.category_id WHERE q.id = :one AND q.deleted_at IS NULL"
                    + visible(null, null, false, p)).params(p).count() > 0) {
                return r;
            }
        }
        throw new ApiError(HttpStatus.NOT_FOUND, "Request not found", "REQUEST_NOT_FOUND");
    }

    private UUID category(UUID categoryId) {
        if (categoryId == null) return null;
        List<String> sector = cs.sql("SELECT sector_code FROM asset_category WHERE id = :id AND deleted_at IS NULL").param("id", categoryId)
                .list(r -> r.getString(0));
        if (sector.isEmpty() || !scope.reaches(null, sector.getFirst())) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Category not found", "CATEGORY_NOT_FOUND");
        }
        return categoryId;
    }

    private int issuedCount(UUID requestId) {
        Long n = cs.sql("SELECT count(*) FROM biz_request_issue WHERE request_id = :id AND deleted_at IS NULL").param("id", requestId).scalar(Long.class);
        return n == null ? 0 : n.intValue();
    }

    private RequestView detail(EquipmentRequest r) {
        Map<String, Object> p = new HashMap<>();
        p.put("one", r.getId());
        RequestView v = views(" AND q.id = :one", p, 1).getFirst();
        List<IssueView> issues = cs.sql("SELECT a.id, a.code, a.name, i.custody_id, i.issued_at, (a.custodian_membership_id = :requester)"
                        + " FROM biz_request_issue i JOIN asset a ON a.id = i.asset_id WHERE i.request_id = :id AND i.deleted_at IS NULL"
                        + " ORDER BY i.issued_at, a.code")
                .param("id", r.getId()).param("requester", r.getRequesterMembershipId())
                .list(x -> new IssueView((UUID) x.get(0), x.getString(1), x.getString(2), (UUID) x.get(3), x.getOffsetDateTime(4), x.bool(5)));
        return new RequestView(v.id(), v.number(), v.requesterMembershipId(), v.requesterName(), v.branchId(), v.branchName(), v.categoryId(),
                v.categoryName(), v.sectorCode(), v.item(), v.quantity(), v.issued(), v.reason(), v.neededBy(), v.priority(), v.status(), v.overdue(),
                v.decidedByMembershipId(), v.decidedByName(), v.decidedAt(), v.decisionNote(), v.orderedOn(), v.expectedOn(), v.fulfilledAt(),
                v.cancelledAt(), v.createdBy(), v.createdAt(), v.version(), v.mine(), issues);
    }

    private List<RequestView> views(String where, Map<String, Object> p, int limit) {
        List<Row> rows = cs.sql("SELECT q.id, q.number, q.requester_membership_id, q.branch_id, b.name, q.category_id, c.name, c.sector_code, q.item,"
                        + " q.quantity, (SELECT count(*) FROM biz_request_issue i WHERE i.request_id = q.id AND i.deleted_at IS NULL), q.reason,"
                        + " q.needed_by, q.priority, q.status, q.decided_by_membership_id, q.decided_at, q.decision_note, q.ordered_on, q.expected_on,"
                        + " q.fulfilled_at, q.cancelled_at, q.created_by, q.created_at, q.version"
                        + " FROM biz_request q JOIN branch b ON b.id = q.branch_id LEFT JOIN asset_category c ON c.id = q.category_id"
                        + " WHERE q.deleted_at IS NULL" + where + " ORDER BY q.created_at DESC, q.number DESC LIMIT " + limit)
                .params(p).list(x -> x);
        Set<UUID> people = new HashSet<>();
        for (Row x : rows) {
            people.add((UUID) x.get(2));
            if (x.get(15) != null) people.add((UUID) x.get(15));
        }
        Map<UUID, String> names = scope.names(people);
        UUID me = BusinessScope.membership();
        LocalDate today = AppTime.today();
        List<RequestView> out = new ArrayList<>(rows.size());
        for (Row x : rows) {
            EquipmentRequest.Status status = EquipmentRequest.Status.valueOf(x.getString(14));
            LocalDate neededBy = x.getLocalDate(12);
            UUID requester = (UUID) x.get(2);
            UUID decidedBy = (UUID) x.get(15);
            out.add(new RequestView((UUID) x.get(0), x.getString(1), requester, names.get(requester), (UUID) x.get(3), x.getString(4),
                    (UUID) x.get(5), x.getString(6), x.getString(7), x.getString(8), x.intValue(9), x.intValue(10), x.getString(11), neededBy,
                    EquipmentRequest.Priority.valueOf(x.getString(13)), status, BusinessRules.overdue(status, neededBy, today), decidedBy,
                    decidedBy == null ? null : names.get(decidedBy), x.getOffsetDateTime(16), x.getString(17), x.getLocalDate(18),
                    x.getLocalDate(19), x.getOffsetDateTime(20), x.getOffsetDateTime(21), x.getString(22), x.getOffsetDateTime(23),
                    x.longValue(24), requester.equals(me), null));
        }
        return out;
    }
}
