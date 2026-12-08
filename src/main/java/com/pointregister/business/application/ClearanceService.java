package com.pointregister.business.application;

import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.application.CustodyService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.asset.domain.AssetEventType;
import com.pointregister.business.domain.ClearanceItem;
import com.pointregister.business.domain.LeaverClearance;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Row;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.report.application.JasperPdf;
import com.pointregister.report.application.ReportDocument;
import com.pointregister.report.application.ReportLayouts;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.BiPredicate;

/**
 * LEAVER_CLEARANCE: when a member leaves, every asset they hold is settled before they go: given back (with its
 * condition), handed to someone else, or lost (marked missing), each with a charge to the leaver if any. The clearance
 * lists what they held when it started and anything they were given since; an asset given back another way counts as
 * returned. It is completed once nothing is left, and its certificate is issued. Seen by the leaver's home branch;
 * each asset only in reach.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class ClearanceService {
    static final String FEATURE = "LEAVER_CLEARANCE";
    private static final String NAME = "Leaver clearance";
    private static final String RETURNED_ELSEWHERE = "Given back outside the clearance";

    private final CrudService cs;
    private final BusinessScope scope;
    private final AssetService assets;
    private final CustodyService custody;
    private final AssetLedger ledger;
    private final OrgCounters counters;

    public ClearanceService(CrudService cs, BusinessScope scope, AssetService assets, CustodyService custody, AssetLedger ledger,
                            OrgCounters counters) {
        this.cs = cs;
        this.scope = scope;
        this.assets = assets;
        this.custody = custody;
        this.ledger = ledger;
        this.counters = counters;
    }

    // ---- views and requests

    public record StartIn(UUID membershipId, LocalDate lastDay, LeaverClearance.Reason reason, String note) {
    }

    /**
     * {@code outcome}: RETURNED ({@code condition}), REASSIGNED ({@code toMembershipId}, {@code condition}) or LOST
     * (marked missing). {@code chargeAmount}: what the leaver is charged ({@code currency} defaults to the asset's).
     * {@code version}: the clearance's.
     */
    public record ResolveIn(Long version, ClearanceItem.Outcome outcome, Asset.Condition condition, UUID toMembershipId, BigDecimal chargeAmount,
                            String currency, String note) {
    }

    public record Decision(Long version, String note) {
    }

    /**
     * {@code itemId} null: an asset the leaver was given after the clearance started (added on its next change).
     * {@code heldNow}: still with the leaver.
     */
    public record ItemView(UUID itemId, UUID assetId, String code, String name, String categoryName, UUID branchId, String branchName,
                           String custodyKind, BigDecimal acquisitionCost, String assetCurrency, boolean heldNow, ClearanceItem.Outcome outcome,
                           OffsetDateTime resolvedAt, String condition, UUID toMembershipId, String toName, BigDecimal chargeAmount, String currency,
                           String note) {
    }

    /**
     * Counts of the assets in reach ({@code items}: all of them; {@code pending}: not settled yet); {@code outOfReach}
     * and {@code outOfReachPending}: the others. {@code charges}: by currency. {@code overdue}: open after the last day.
     * {@code itemList}: in the detail only (null in lists).
     */
    public record ClearanceView(UUID id, String number, UUID membershipId, String memberName, String memberEmail, String memberStatus,
                                UUID branchId, String branchName, LocalDate lastDay, LeaverClearance.Reason reason, LeaverClearance.Status status,
                                boolean overdue, int items, int pending, int returned, int reassigned, int lost, int outOfReach,
                                int outOfReachPending, Map<String, BigDecimal> charges, OffsetDateTime clearedAt, UUID clearedByMembershipId,
                                String clearedByName, OffsetDateTime cancelledAt, String note, String createdBy, OffsetDateTime createdAt,
                                long version, List<ItemView> itemList) {
    }

    public record Clearances(int count, Map<LeaverClearance.Status, Integer> byStatus, int overdue, boolean truncated, List<ClearanceView> list) {
    }

    /** What a member holds now (before starting a clearance): the assets in reach, how many more, and an open clearance. */
    public record Holdings(UUID membershipId, String memberName, String memberStatus, List<ItemView> items, int outOfReach, UUID openClearanceId,
                           String openClearanceNumber) {
    }

    public record Pdf(String fileName, byte[] bytes) {
    }

    // ---- reading

    /**
     * {@code GET /business/clearances}: newest first; {@code q}: number or the leaver's name; {@code overdue}: only the
     * open ones past the leaver's last day. The counts by status and overdue are of the other filters, not these two.
     */
    public Clearances list(LeaverClearance.Status status, boolean overdue, UUID branchId, String sector, String q) {
        scope.require(FEATURE, NAME);
        Map<String, Object> p = new HashMap<>();
        String where = scope.on("l.branch_id", null, branchId, null, p) + seen(p);
        String code = scope.sectorCode(sector);
        if (code != null) {
            where += " AND EXISTS (SELECT 1 FROM asset sa WHERE sa.sector_code = :sector AND sa.deleted_at IS NULL AND (sa.id IN (SELECT si.asset_id"
                    + " FROM biz_clearance_item si WHERE si.clearance_id = l.id AND si.deleted_at IS NULL)"
                    + " OR (l.status = 'OPEN' AND sa.custodian_membership_id = l.membership_id)))";
            p.put("sector", code);
        }
        String text = BusinessRules.text(q, 100);
        if (text != null) {
            where += " AND (l.number ILIKE :q OR l.member_name ILIKE :q)";
            p.put("q", "%" + text.replace("%", "").replace("_", "") + "%");
        }
        p.put("today", AppTime.today());
        Map<LeaverClearance.Status, Integer> byStatus = new EnumMap<>(LeaverClearance.Status.class);
        for (LeaverClearance.Status s : LeaverClearance.Status.values()) byStatus.put(s, 0);
        int[] totals = new int[2];
        cs.sql("SELECT l.status, count(*), count(*) FILTER (WHERE l.status = 'OPEN' AND l.last_day < :today) FROM biz_clearance l"
                        + " WHERE l.deleted_at IS NULL" + where + " GROUP BY l.status")
                .params(p).list(r -> {
                    byStatus.put(LeaverClearance.Status.valueOf(r.getString(0)), r.intValue(1));
                    totals[0] += r.intValue(1);
                    totals[1] += r.intValue(2);
                    return null;
                });
        if (status != null) {
            where += " AND l.status = :status";
            p.put("status", status.name());
        }
        if (overdue) where += " AND l.status = 'OPEN' AND l.last_day < :today";
        List<ClearanceView> rows = views(where, p, BusinessScope.MAX_ROWS + 1, false);
        boolean truncated = rows.size() > BusinessScope.MAX_ROWS;
        if (truncated) rows = rows.subList(0, BusinessScope.MAX_ROWS);
        return new Clearances(totals[0], byStatus, totals[1], truncated, rows);
    }

    /** {@code GET /business/clearances/{id}}: with its assets in reach. */
    public ClearanceView get(UUID id) {
        scope.require(FEATURE, NAME);
        return detail(visible(id));
    }

    /** {@code GET /business/clearances/holdings?membershipId=}: 404 {@code MEMBER_NOT_FOUND} (none, or home branch out of reach). */
    public Holdings holdings(UUID membershipId) {
        scope.require(FEATURE, NAME);
        Row m = member(membershipId);
        BiPredicate<UUID, String> reach = scope.reach();
        List<Row> held = held(membershipId);
        List<ItemView> items = new ArrayList<>();
        int out = 0;
        for (Row x : held) {
            if (!reach.test((UUID) x.get(5), x.getString(10))) {
                out++;
                continue;
            }
            items.add(new ItemView(null, (UUID) x.get(0), x.getString(1), x.getString(2), x.getString(3), (UUID) x.get(5), x.getString(4),
                    x.getString(6), x.getBigDecimal(7), x.getString(8), true, null, null, null, null, null, null, null, null));
        }
        LeaverClearance open = LeaverClearance.query(cs.getEm()).where(LeaverClearance._membershipId, membershipId)
                .andWhere(LeaverClearance._status, LeaverClearance.Status.OPEN).andWhereIsNull(LeaverClearance._deletedAt).execute();
        boolean openSeen = open != null && scope.reaches(open.getBranchId(), null);
        return new Holdings(membershipId, m.getString(1), m.getString(2), items, out, openSeen ? open.getId() : null,
                openSeen ? open.getNumber() : null);
    }

    /** {@code GET /business/clearances/{id}/certificate}: the clearance certificate (PDF). 409 {@code CLEARANCE_NOT_CLEARED}. */
    public Pdf certificate(UUID id) {
        scope.require(FEATURE, NAME);
        LeaverClearance l = visible(id);
        if (l.getStatus() != LeaverClearance.Status.CLEARED) {
            throw new ApiError(HttpStatus.CONFLICT, "The certificate is issued once the clearance is completed.", "CLEARANCE_NOT_CLEARED");
        }
        ClearanceView v = detail(l);
        DateTimeFormatter day = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
        ReportDocument.TableBuilder rows = new ReportDocument.TableBuilder("Assets settled", ReportLayouts.BIZ_CLEARANCE_ITEMS);
        int n = 0;
        for (ItemView i : v.itemList()) {
            String outcome = i.outcome() == null ? "" : switch (i.outcome()) {
                case RETURNED -> "Returned";
                case REASSIGNED -> "Handed to " + (i.toName() == null ? "another member" : i.toName());
                case LOST -> "Lost";
            };
            rows.row(++n, i.code(), i.name(), outcome, i.condition() == null ? "" : label(i.condition()),
                    i.chargeAmount() == null || i.chargeAmount().signum() == 0 ? "" : i.currency() + " " + i.chargeAmount().toPlainString());
        }
        List<ReportDocument.Fact> facts = new ArrayList<>();
        facts.add(new ReportDocument.Fact("Clearance", v.number()));
        facts.add(new ReportDocument.Fact("Leaver", v.memberName() + (v.memberEmail() == null ? "" : " (" + v.memberEmail() + ")")));
        facts.add(new ReportDocument.Fact("Branch", v.branchName()));
        facts.add(new ReportDocument.Fact("Reason", label(v.reason().name())));
        facts.add(new ReportDocument.Fact("Last day", day.format(v.lastDay())));
        facts.add(new ReportDocument.Fact("Cleared on", day.format(v.clearedAt().atZoneSameInstant(AppTime.ZONE).toLocalDate())
                + (v.clearedByName() == null ? "" : ", by " + v.clearedByName())));
        facts.add(new ReportDocument.Fact("Assets", String.valueOf(n)));
        if (v.outOfReach() > 0) facts.add(new ReportDocument.Fact("Other assets", v.outOfReach() + " (outside your reach)"));
        if (!v.charges().isEmpty()) {
            StringJoiner c = new StringJoiner(", ");
            v.charges().forEach((cur, amt) -> c.add(cur + " " + amt.toPlainString()));
            facts.add(new ReportDocument.Fact("Charged to the leaver", c.toString()));
        }
        if (v.note() != null) facts.add(new ReportDocument.Fact("Note", v.note()));
        String org = cs.sql("SELECT name FROM organisation WHERE id = :id").param("id", l.getOrganisationId()).scalar(String.class);
        ReportDocument doc = new ReportDocument("Clearance certificate " + v.number(), org, facts, List.of(rows.build()), null, null, true,
                List.of("Leaver (" + v.memberName() + ")", "Cleared by (for " + org + ")"));
        return new Pdf("clearance-certificate-" + v.number() + ".pdf", JasperPdf.render(doc));
    }

    // ---- writing

    /**
     * {@code POST /business/clearances}: lists the assets the member holds now. 400 {@code LAST_DAY_REQUIRED},
     * {@code DATE_INVALID} (more than a year away), {@code REASON_REQUIRED}, {@code TEXT_TOO_LONG}; 404
     * {@code MEMBER_NOT_FOUND}; 409 {@code CLEARANCE_OPEN} (one is open for them already).
     */
    @Transactional
    public ClearanceView start(StartIn in) {
        scope.require(FEATURE, NAME);
        if (in == null) throw new ApiError(HttpStatus.NOT_FOUND, "Member not found", "MEMBER_NOT_FOUND");
        Row m = member(in.membershipId());
        LocalDate today = AppTime.today();
        if (in.lastDay() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the leaver's last day.", "LAST_DAY_REQUIRED");
        if (in.lastDay().isBefore(today.minusYears(1)) || in.lastDay().isAfter(today.plusYears(1))) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The last day is within a year of today.", "DATE_INVALID");
        }
        if (in.reason() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the reason for leaving.", "REASON_REQUIRED");
        String note = BusinessRules.text(in.note(), 1000);
        // one start at a time per member: the open-clearance check below holds
        cs.sql("SELECT id FROM membership WHERE id = :id FOR UPDATE").param("id", in.membershipId()).list(r -> r);
        if (LeaverClearance.query(cs.getEm()).where(LeaverClearance._membershipId, in.membershipId())
                .andWhere(LeaverClearance._status, LeaverClearance.Status.OPEN).andWhereIsNull(LeaverClearance._deletedAt).execute() != null) {
            throw new ApiError(HttpStatus.CONFLICT, "A clearance is open for this member already.", "CLEARANCE_OPEN");
        }
        LeaverClearance l = new LeaverClearance();
        l.setMembershipId(in.membershipId());
        l.setMemberName(m.getString(1));
        l.setBranchId((UUID) m.get(0));
        l.setLastDay(in.lastDay());
        l.setReason(in.reason());
        l.setStatus(LeaverClearance.Status.OPEN);
        l.setNote(note);
        int year = today.getYear();
        l.setNumber(BusinessRules.number("LC", year, counters.next(CurrentUser.organisationId(), "biz_clearance-" + year)));
        cs.save(l);
        cs.getEm().flush();
        resync(l);
        cs.getEm().flush();
        return detail(l);
    }

    /**
     * {@code POST /business/clearances/{id}/items/{assetId}/resolve}: see {@link ResolveIn}. 400 {@code OUTCOME_REQUIRED},
     * {@code MEMBER_REQUIRED}, {@code SAME_MEMBER}, {@code AMOUNT_INVALID}, {@code CURRENCY_INVALID}; 404
     * {@code ASSET_NOT_FOUND} (not on it, or out of reach), {@code NOT_FOUND} (the member it goes to); 409
     * {@code CLEARANCE_CLOSED}, {@code ALREADY_RESOLVED}, {@code VERSION_CONFLICT}, and custody's {@code ASSET_HELD},
     * {@code CUSTODIAN_INACTIVE}.
     */
    @Transactional
    public ClearanceView resolve(UUID id, UUID assetId, ResolveIn in) {
        scope.require(FEATURE, NAME);
        LeaverClearance l = visible(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        requireOpen(l);
        scope.lockAndBump(l, in.version());
        resync(l);
        cs.getEm().flush();
        ClearanceItem item = assetId == null ? null : ClearanceItem.query(cs.getEm()).where(ClearanceItem._clearanceId, l.getId())
                .andWhere(ClearanceItem._assetId, assetId).andWhereIsNull(ClearanceItem._deletedAt).execute();
        if (item == null) throw new ApiError(HttpStatus.NOT_FOUND, "Asset not found", "ASSET_NOT_FOUND");
        AssetService.AssetView a = assets.get(assetId);
        if (item.getOutcome() != null) throw new ApiError(HttpStatus.CONFLICT, a.code() + " is settled already.", "ALREADY_RESOLVED");
        if (in.outcome() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say what happened to the asset.", "OUTCOME_REQUIRED");
        if (in.outcome() == ClearanceItem.Outcome.REASSIGNED) {
            if (in.toMembershipId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose who takes the asset over.", "MEMBER_REQUIRED");
            if (in.toMembershipId().equals(l.getMembershipId())) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "The asset goes to someone other than the leaver.", "SAME_MEMBER");
            }
        }
        BigDecimal charge = BusinessRules.money(in.chargeAmount());
        String currency = charge == null ? null : BusinessRules.currency(in.currency(), a.currency() == null ? "GHS" : a.currency());
        String note = BusinessRules.text(in.note(), 500);
        String custodyNote = "Clearance " + l.getNumber() + (note == null ? "" : ": " + note);
        Asset.Condition back = in.outcome() == ClearanceItem.Outcome.LOST ? null : in.condition();
        CustodyService.TakeBack takeBack = new CustodyService.TakeBack(a.version(), back, null, custodyNote, null);
        CustodyService.Result done = "CHECKOUT".equals(openKind(assetId)) ? custody.checkin(assetId, takeBack) : custody.returnAsset(assetId, takeBack);
        switch (in.outcome()) {
            case REASSIGNED -> custody.assign(assetId, new CustodyService.HandOut(done.asset().version(), in.toMembershipId(), null, null, custodyNote, null));
            case LOST -> {
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("clearanceId", l.getId().toString());
                data.put("clearance", l.getNumber());
                data.put("note", "Lost by the leaver" + (note == null ? "" : ": " + note));
                ledger.apply(assetId, AssetEventType.STATUS_CHANGED, AssetLedger.Change.none().withStatus(Asset.Status.MISSING), data);
            }
            default -> {
            }
        }
        item.setOutcome(in.outcome());
        item.setResolvedAt(AppTime.now());
        item.setCondition(back == null ? null : back.name());
        item.setToMembershipId(in.outcome() == ClearanceItem.Outcome.REASSIGNED ? in.toMembershipId() : null);
        item.setChargeAmount(charge);
        item.setCurrency(currency);
        item.setNote(note);
        cs.save(item);
        cs.getEm().flush();
        return detail(l);
    }

    /**
     * {@code POST /business/clearances/{id}/complete}: 409 {@code ITEMS_PENDING} while an asset (in reach or not) is
     * not settled, {@code CLEARANCE_CLOSED}, {@code VERSION_CONFLICT}.
     */
    @Transactional
    public ClearanceView complete(UUID id, Decision in) {
        scope.require(FEATURE, NAME);
        LeaverClearance l = visible(id);
        requireOpen(l);
        scope.lock(l, in == null ? null : in.version());
        resync(l);
        cs.getEm().flush();
        Long pending = cs.sql("SELECT count(*) FROM biz_clearance_item WHERE clearance_id = :id AND deleted_at IS NULL AND outcome IS NULL")
                .param("id", l.getId()).scalar(Long.class);
        if (pending != null && pending > 0) {
            throw new ApiError(HttpStatus.CONFLICT, pending + (pending == 1 ? " asset is" : " assets are") + " not settled yet.", "ITEMS_PENDING");
        }
        String note = BusinessRules.text(in.note(), 1000);
        if (note != null) l.setNote(note);
        l.setStatus(LeaverClearance.Status.CLEARED);
        l.setClearedAt(AppTime.now());
        l.setClearedByMembershipId(BusinessScope.membership());
        cs.save(l);
        cs.getEm().flush();
        return detail(l);
    }

    /** {@code POST /business/clearances/{id}/cancel}: assets already settled stay so. 409 {@code CLEARANCE_CLOSED}. */
    @Transactional
    public ClearanceView cancel(UUID id, Decision in) {
        scope.require(FEATURE, NAME);
        LeaverClearance l = visible(id);
        requireOpen(l);
        scope.lock(l, in == null ? null : in.version());
        String note = BusinessRules.text(in.note(), 1000);
        if (note != null) l.setNote(note);
        l.setStatus(LeaverClearance.Status.CANCELLED);
        l.setCancelledAt(AppTime.now());
        cs.save(l);
        cs.getEm().flush();
        return detail(l);
    }

    // ---- inside

    /**
     * Brings the list up to date: an asset the leaver was given since is added; one no longer with them, not settled,
     * counts as returned.
     */
    private void resync(LeaverClearance l) {
        Map<UUID, ClearanceItem> items = new HashMap<>();
        for (ClearanceItem i : ClearanceItem.query(cs.getEm()).where(ClearanceItem._clearanceId, l.getId()).andWhereIsNull(ClearanceItem._deletedAt).list()) {
            items.put(i.getAssetId(), i);
        }
        Set<UUID> heldNow = new HashSet<>();
        for (Row x : held(l.getMembershipId())) {
            UUID assetId = (UUID) x.get(0);
            heldNow.add(assetId);
            ClearanceItem i = items.get(assetId);
            if (i == null) {
                i = new ClearanceItem();
                i.setClearanceId(l.getId());
                i.setAssetId(assetId);
                i.setCustodyKind(x.getString(6));
                cs.save(i);
            } else if (i.getOutcome() != null) {
                // settled (or lost and found), then given back to the leaver: settle it again
                i.setOutcome(null);
                i.setResolvedAt(null);
                i.setCondition(null);
                i.setToMembershipId(null);
                i.setChargeAmount(null);
                i.setCurrency(null);
                i.setNote(null);
                i.setCustodyKind(x.getString(6));
                cs.save(i);
            }
        }
        for (ClearanceItem i : items.values()) {
            if (i.getOutcome() == null && !heldNow.contains(i.getAssetId())) {
                i.setOutcome(ClearanceItem.Outcome.RETURNED);
                i.setResolvedAt(AppTime.now());
                i.setNote(RETURNED_ELSEWHERE);
                cs.save(i);
            }
        }
    }

    /** The assets the member holds: id, code, name, category, branch name, branch id, custody kind, cost, currency, -, sector. */
    private List<Row> held(UUID membershipId) {
        return cs.sql("SELECT a.id, a.code, a.name, c.name, b.name, a.branch_id,"
                        + " (SELECT k.kind FROM custody_assignment k WHERE k.asset_id = a.id AND k.membership_id = :m AND k.returned_at IS NULL"
                        + " AND k.deleted_at IS NULL ORDER BY k.out_at DESC LIMIT 1), a.acquisition_cost, a.currency, a.status, a.sector_code"
                        + " FROM asset a JOIN branch b ON b.id = a.branch_id LEFT JOIN asset_category c ON c.id = a.category_id"
                        + " WHERE a.custodian_membership_id = :m AND a.deleted_at IS NULL ORDER BY a.code")
                .param("m", membershipId).list(r -> r);
    }

    private String openKind(UUID assetId) {
        return cs.sql("SELECT kind FROM custody_assignment WHERE asset_id = :a AND returned_at IS NULL AND deleted_at IS NULL ORDER BY out_at DESC")
                .param("a", assetId).scalar(String.class);
    }

    /** The member: home branch, name, status, email; 404 {@code MEMBER_NOT_FOUND} when none or the home branch is out of reach. */
    private Row member(UUID membershipId) {
        List<Row> rows = membershipId == null ? List.of() : cs.sql("SELECT m.home_branch_id, COALESCE(NULLIF(btrim(u.full_name), ''), u.email::text),"
                        + " m.status, u.email::text FROM membership m JOIN app_user u ON u.id = m.user_id WHERE m.id = :id AND m.deleted_at IS NULL AND NOT m.service")
                .param("id", membershipId).list(r -> r);
        if (rows.isEmpty() || !scope.reaches((UUID) rows.getFirst().get(0), null)) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Member not found", "MEMBER_NOT_FOUND");
        }
        return rows.getFirst();
    }

    private void requireOpen(LeaverClearance l) {
        if (l.getStatus() != LeaverClearance.Status.OPEN) {
            throw new ApiError(HttpStatus.CONFLICT, "This clearance is " + BusinessRules.word(l.getStatus().name()) + ".", "CLEARANCE_CLOSED");
        }
    }

    /** The clearance, its branch in reach; 404 {@code CLEARANCE_NOT_FOUND} otherwise. */
    private LeaverClearance visible(UUID id) {
        LeaverClearance l = id == null ? null
                : LeaverClearance.query(cs.getEm()).where(LeaverClearance._id, id).andWhereIsNull(LeaverClearance._deletedAt).execute();
        if (l != null && scope.reaches(l.getBranchId(), null)) {
            Map<String, Object> p = new HashMap<>();
            p.put("one", id);
            if (cs.sql("SELECT l.id FROM biz_clearance l WHERE l.id = :one" + seen(p)).params(p).count() > 0) return l;
        }
        throw new ApiError(HttpStatus.NOT_FOUND, "Clearance not found", "CLEARANCE_NOT_FOUND");
    }

    /**
     * For a member limited to some sectors (on {@code l}): the clearances with an asset of their sectors, and those
     * with no asset at all.
     */
    private String seen(Map<String, Object> p) {
        String codes = scope.sectorCodesParam(p);
        if (codes == null) return "";
        String set = " FROM asset ca WHERE ca.deleted_at IS NULL AND (ca.id IN (SELECT ci.asset_id FROM biz_clearance_item ci"
                + " WHERE ci.clearance_id = l.id AND ci.deleted_at IS NULL) OR (l.status = 'OPEN' AND ca.custodian_membership_id = l.membership_id))";
        return " AND (NOT EXISTS (SELECT 1" + set + ") OR EXISTS (SELECT 1" + set + " AND ca.sector_code IN (" + codes + ")))";
    }

    private ClearanceView detail(LeaverClearance l) {
        Map<String, Object> p = new HashMap<>();
        p.put("one", l.getId());
        return views(" AND l.id = :one", p, 1, true).getFirst();
    }

    private List<ClearanceView> views(String where, Map<String, Object> p, int limit, boolean withItems) {
        List<Row> rows = cs.sql("SELECT l.id, l.number, l.membership_id, l.member_name, u.email::text, m.status, l.branch_id, b.name, l.last_day,"
                        + " l.reason, l.status, l.cleared_at, l.cleared_by_membership_id, l.cancelled_at, l.note, l.created_by, l.created_at, l.version"
                        + " FROM biz_clearance l JOIN branch b ON b.id = l.branch_id LEFT JOIN membership m ON m.id = l.membership_id"
                        + " LEFT JOIN app_user u ON u.id = m.user_id WHERE l.deleted_at IS NULL" + where
                        + " ORDER BY l.created_at DESC, l.number DESC LIMIT " + limit)
                .params(p).list(r -> r);
        if (rows.isEmpty()) return List.of();
        List<UUID> ids = rows.stream().map(r -> (UUID) r.get(0)).toList();
        Map<UUID, List<ItemView>> items = new HashMap<>();
        Map<UUID, int[]> hidden = new HashMap<>();
        BiPredicate<UUID, String> reach = scope.reach();
        List<Row> itemRows = new ArrayList<>();
        for (int from = 0; from < ids.size(); from += 1000) {
            itemRows.addAll(cs.sql("SELECT x.clearance_id, x.id, a.id, a.code, a.name, c.name, a.branch_id, b.name, x.custody_kind, a.acquisition_cost,"
                            + " a.currency, (a.custodian_membership_id = l.membership_id), x.outcome, x.resolved_at, x.condition, x.to_membership_id,"
                            + " x.charge_amount, x.currency, x.note, a.sector_code"
                            + " FROM biz_clearance_item x JOIN biz_clearance l ON l.id = x.clearance_id JOIN asset a ON a.id = x.asset_id"
                            + " JOIN branch b ON b.id = a.branch_id LEFT JOIN asset_category c ON c.id = a.category_id"
                            + " WHERE x.clearance_id IN (:ids) AND x.deleted_at IS NULL"
                            + " UNION ALL"
                            + " SELECT l.id, NULL, a.id, a.code, a.name, c.name, a.branch_id, b.name,"
                            + " (SELECT k.kind FROM custody_assignment k WHERE k.asset_id = a.id AND k.membership_id = l.membership_id"
                            + " AND k.returned_at IS NULL AND k.deleted_at IS NULL ORDER BY k.out_at DESC LIMIT 1), a.acquisition_cost, a.currency, true,"
                            + " NULL, NULL, NULL, NULL, NULL, NULL, NULL, a.sector_code"
                            + " FROM biz_clearance l JOIN asset a ON a.custodian_membership_id = l.membership_id AND a.deleted_at IS NULL"
                            + " JOIN branch b ON b.id = a.branch_id LEFT JOIN asset_category c ON c.id = a.category_id"
                            + " WHERE l.id IN (:ids) AND l.status = 'OPEN' AND NOT EXISTS (SELECT 1 FROM biz_clearance_item y WHERE y.clearance_id = l.id"
                            + " AND y.asset_id = a.id AND y.deleted_at IS NULL)")
                    .param("ids", ids.subList(from, Math.min(ids.size(), from + 1000))).list(r -> r));
        }
        Set<UUID> people = new HashSet<>();
        for (Row x : itemRows) if (x.get(15) != null) people.add((UUID) x.get(15));
        for (Row r : rows) if (r.get(12) != null) people.add((UUID) r.get(12));
        Map<UUID, String> names = scope.names(people);
        for (Row x : itemRows) {
            UUID clearance = (UUID) x.get(0);
            boolean pending = x.get(12) == null;
            if (!reach.test((UUID) x.get(6), x.getString(19))) {
                int[] h = hidden.computeIfAbsent(clearance, k -> new int[2]);
                h[0]++;
                if (pending) h[1]++;
                continue;
            }
            UUID to = (UUID) x.get(15);
            items.computeIfAbsent(clearance, k -> new ArrayList<>()).add(new ItemView((UUID) x.get(1), (UUID) x.get(2), x.getString(3), x.getString(4),
                    x.getString(5), (UUID) x.get(6), x.getString(7), x.getString(8), x.getBigDecimal(9), x.getString(10), x.bool(11),
                    pending ? null : ClearanceItem.Outcome.valueOf(x.getString(12)), x.getOffsetDateTime(13), x.getString(14), to,
                    to == null ? null : names.get(to), x.getBigDecimal(16), x.getString(17), x.getString(18)));
        }
        LocalDate today = AppTime.today();
        List<ClearanceView> out = new ArrayList<>(rows.size());
        for (Row r : rows) {
            UUID id = (UUID) r.get(0);
            List<ItemView> list = items.getOrDefault(id, List.of()).stream().sorted(Comparator.comparing(ItemView::code)).toList();
            int pending = 0, returned = 0, reassigned = 0, lost = 0;
            Map<String, BigDecimal> charges = new TreeMap<>();
            for (ItemView i : list) {
                if (i.outcome() == null) pending++;
                else if (i.outcome() == ClearanceItem.Outcome.RETURNED) returned++;
                else if (i.outcome() == ClearanceItem.Outcome.REASSIGNED) reassigned++;
                else lost++;
                if (i.chargeAmount() != null && i.chargeAmount().signum() > 0) charges.merge(i.currency(), i.chargeAmount(), BigDecimal::add);
            }
            int[] h = hidden.getOrDefault(id, new int[2]);
            LeaverClearance.Status status = LeaverClearance.Status.valueOf(r.getString(10));
            LocalDate lastDay = r.getLocalDate(8);
            UUID clearedBy = (UUID) r.get(12);
            out.add(new ClearanceView(id, r.getString(1), (UUID) r.get(2), r.getString(3), r.getString(4), r.getString(5), (UUID) r.get(6),
                    r.getString(7), lastDay, LeaverClearance.Reason.valueOf(r.getString(9)), status,
                    status == LeaverClearance.Status.OPEN && lastDay.isBefore(today), list.size(), pending, returned, reassigned, lost, h[0], h[1],
                    charges, r.getOffsetDateTime(11), clearedBy, clearedBy == null ? null : names.get(clearedBy), r.getOffsetDateTime(13),
                    r.getString(14), r.getString(15), r.getOffsetDateTime(16), r.longValue(17), withItems ? list : null));
        }
        return out;
    }

    private static String label(String code) {
        String s = code.toLowerCase(Locale.ROOT).replace('_', ' ');
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
