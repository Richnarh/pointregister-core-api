package com.pointregister.retail.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.retail.application.RetailRules.OutletFlag;
import com.pointregister.retail.application.RetailRules.RecoveryReason;
import com.pointregister.retail.domain.RetailOutlet;
import com.pointregister.retail.domain.SalesVolume;
import com.pointregister.site.application.SiteService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;

/**
 * The Retail and Warehousing pack's own features, on the shared customer sites block (a RETAIL site is an outlet, a
 * placement is a cooler, freezer or display there; placing, auditing and recovering are the block's):
 * <ul>
 *   <li>OUTLET_ASSETS: the outlets with their profile (trade, route, sales representative, how often audited), the
 *       equipment placed at each, and the cases each asset sells a month against its minimum monthly volume.</li>
 *   <li>FIELD_AUDITS: the audit plan (outlets due, by route) and what the audits found.</li>
 *   <li>RECOVERY: the assets to bring back (missing at the last audit, short of their minimum three months running,
 *       nothing sold), the recoveries asked for and what came of them.</li>
 * </ul>
 * Every view keeps to the branches in reach (the branch asked for and those below) and the RETAIL sector in reach.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class RetailService {
    public static final int MAX_ROWS = 5000;
    private static final String SECTOR = "RETAIL";
    private static final int DEFAULT_AUDIT_DAYS = 90;
    private static final int MAX_LINES = 500;

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final SectorFeatures features;
    private final SiteService sites;

    public RetailService(CrudService cs, AccessService access, BranchService branches, SectorFeatures features, SiteService sites) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.features = features;
        this.sites = sites;
    }

    // ---- views and requests

    /** Only the values sent change; "" empties the route, the representative or the note. Version: the profile's, once it has one. */
    public record OutletChange(Long version, RetailOutlet.OutletType outletType, String route, String salesRep, Integer auditDays, String note) {
    }

    /**
     * An outlet (a RETAIL customer site) with its profile ({@code profiled} false: none yet, the defaults shown) and
     * its placed equipment the viewer reaches: how many, missing at the last audit, below their minimum last month,
     * with a recovery asked for; the cases sold last month; when the next audit is due. {@code version}: the profile's.
     */
    public record OutletView(UUID siteId, String code, String name, String siteStatus, UUID branchId, String branchName, String customerName,
                             String address, String contactName, String contactPhone, BigDecimal lat, BigDecimal lng, boolean profiled,
                             RetailOutlet.OutletType outletType, String route, String salesRep, int auditDays, String note, int equipment,
                             int notFound, int belowMinimum, int recoveryOpen, int casesLastMonth, OffsetDateTime lastAuditAt, LocalDate auditDue,
                             int daysOverdue, Set<OutletFlag> flags, Long version) {
    }

    /** {@code byType} and {@code flagged} count every outlet in reach (the branch, route and search kept), whatever type and flag were asked for. */
    public record Outlets(int outlets, int equipment, Map<RetailOutlet.OutletType, Integer> byType, Map<OutletFlag, Integer> flagged,
                          boolean truncated, List<OutletView> list) {
    }

    public record MonthCases(LocalDate month, Integer cases) {
    }

    /** A placed asset with its last six months (oldest first; null: no figure) and its run below the minimum. */
    public record Equipment(UUID placementId, UUID assetId, String code, String name, String categoryName, String placementStatus,
                            OffsetDateTime placedAt, String agreementRef, Integer minMonthlyVolume, Integer lastMonthCases, int monthsBelow,
                            Boolean lastFound, OffsetDateTime lastAuditAt, String recoveryReason, LocalDate recoveryDue, List<MonthCases> months,
                            long version) {
    }

    public record AuditLine(UUID auditId, OffsetDateTime auditedAt, int found, int missing, String note) {
    }

    /** {@code months}: the outlet's cases of the last 12 months (oldest first), of every asset ever placed there that the viewer reaches. */
    public record OutletDetail(OutletView outlet, List<Equipment> equipment, List<AuditLine> audits, List<MonthCases> months) {
    }

    /**
     * {@code version}: the figure's, when the month already has one (it is then replaced). A note left out keeps the
     * figure's note; {@code clearNote} (or "") removes it.
     */
    public record VolumeLine(UUID placementId, Integer cases, String note, Long version, Boolean clearNote) {
        public VolumeLine(UUID placementId, Integer cases, String note, Long version) {
            this(placementId, cases, note, version, null);
        }
    }

    /** A route of the outlets in reach ({@code route} null: outlets with none), with its outlets and their equipment. */
    public record RouteCount(String route, int outlets, int equipment) {
    }

    /** {@code truncated}: the outlets stopped at 5000, so the counts are of those. */
    public record Routes(boolean truncated, List<RouteCount> list) {
    }

    /** {@code month}: any day of it. */
    public record VolumeIn(LocalDate month, List<VolumeLine> lines) {
    }

    public record VolumeView(UUID id, UUID placementId, UUID siteId, String siteCode, String siteName, UUID assetId, String assetCode,
                             String assetName, LocalDate month, int cases, Integer minMonthlyVolume, boolean belowMinimum, String note,
                             String updatedBy, long version) {
    }

    public record Volumes(long totalCases, List<MonthCases> byMonth, boolean truncated, List<VolumeView> list) {
    }

    public record RouteStops(String route, int stops, List<OutletView> outlets) {
    }

    /** Outlets with equipment due an audit by {@code until}, by route (no route last), soonest first. */
    public record AuditPlan(LocalDate until, int dueNow, int dueSoon, int neverAudited, List<RouteStops> routes) {
    }

    public record AuditMonth(LocalDate month, int audits, int found, int missing) {
    }

    public record AuditRoute(String route, int outlets, int audited, int dueNow, int found, int missing, BigDecimal foundPercent) {
    }

    /** The audits in [from, to] of what the viewer reaches; {@code dueNow} and {@code neverAudited} are of today. */
    public record AuditSummary(LocalDate from, LocalDate to, int audits, int outletsAudited, int assetsChecked, int found, int missing,
                               BigDecimal foundPercent, int dueNow, int neverAudited, List<AuditMonth> byMonth, List<AuditRoute> byRoute) {
    }

    /** {@code lastMonths}: the last three full months, newest first (null: no figure). */
    public record Candidate(UUID placementId, UUID siteId, String siteCode, String siteName, String route, UUID assetId, String assetCode,
                            String assetName, Set<RecoveryReason> reasons, int monthsBelow, Integer minMonthlyVolume, List<Integer> lastMonths,
                            Boolean lastFound, OffsetDateTime lastAuditAt, OffsetDateTime placedAt, long version, UUID branchId, String branchName) {
    }

    public record OpenRecovery(UUID placementId, UUID siteId, String siteCode, String siteName, String route, UUID assetId, String assetCode,
                               String assetName, String reason, LocalDate due, int daysOverdue, long version, UUID branchId, String branchName) {
    }

    /**
     * {@code byReason} counts every candidate whatever the reason asked for; {@code recovered}, {@code lost} and
     * {@code lostValue} (the lost assets' cost, by currency) are of the last 12 months.
     */
    public record Recovery(int candidates, Map<RecoveryReason, Integer> byReason, int open, int overdue, int recovered, int lost,
                           Map<String, BigDecimal> lostValue, boolean truncated, List<Candidate> list, List<OpenRecovery> requested) {
    }

    /** {@code version}: the placement's, as read (a candidate's or an equipment line's). */
    public record RecoveryItem(UUID placementId, Long version) {
    }

    public record RecoveryIn(List<RecoveryItem> placements, String reason, LocalDate dueDate) {
    }

    /** {@code ?route=none}: the outlets with no route. */
    public static final String NO_ROUTE = "none";

    // ---- outlets (OUTLET_ASSETS)

    /** {@code GET /retail/routes}: the routes of the outlets in reach (?branchId=), by name, then the outlets with none. */
    public Routes routes(UUID branchId) {
        if (!features.enabled("OUTLET_ASSETS") && !features.enabled("FIELD_AUDITS")) require("OUTLET_ASSETS", "Outlet assets");
        Scan scan = scan(branchId, null, null, null);
        Map<String, int[]> byRoute = new TreeMap<>(Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER));
        for (OutletView o : scan.outlets) {
            int[] c = byRoute.computeIfAbsent(o.route(), k -> new int[2]);
            c[0]++;
            c[1] += o.equipment();
        }
        return new Routes(scan.truncated, byRoute.entrySet().stream().map(e -> new RouteCount(e.getKey(), e.getValue()[0], e.getValue()[1])).toList());
    }

    /** {@code GET /retail/outlets}: outlets in reach with their equipment and flags, by name. */
    public Outlets outlets(UUID branchId, String route, RetailOutlet.OutletType type, OutletFlag flag, String q) {
        require("OUTLET_ASSETS", "Outlet assets");
        Scan scan = scan(branchId, route, q, null);
        Map<RetailOutlet.OutletType, Integer> byType = new EnumMap<>(RetailOutlet.OutletType.class);
        Map<OutletFlag, Integer> flagged = new EnumMap<>(OutletFlag.class);
        int equipment = 0;
        List<OutletView> list = new ArrayList<>();
        for (OutletView o : scan.outlets) {
            byType.merge(o.outletType(), 1, Integer::sum);
            o.flags().forEach(f -> flagged.merge(f, 1, Integer::sum));
            equipment += o.equipment();
            if (type != null && o.outletType() != type) continue;
            if (flag != null && !o.flags().contains(flag)) continue;
            list.add(o);
        }
        return new Outlets(scan.outlets.size(), equipment, byType, flagged, scan.truncated, list);
    }

    /** {@code GET /retail/outlets/{siteId}}: an outlet, its equipment with six months each, its audits, its 12 months. 404 {@code OUTLET_NOT_FOUND}. */
    public OutletDetail outlet(UUID siteId) {
        require("OUTLET_ASSETS", "Outlet assets");
        Scan scan = siteId == null ? null : scan(null, null, null, siteId);
        if (scan == null || scan.outlets.isEmpty()) throw new ApiError(HttpStatus.NOT_FOUND, "Outlet not found", "OUTLET_NOT_FOUND");
        OutletView o = scan.outlets.getFirst();
        LocalDate today = AppTime.today();
        LocalDate last = RetailRules.lastMonth(today);
        List<Equipment> equipment = new ArrayList<>();
        for (Placed p : scan.placed.getOrDefault(siteId, List.of())) {
            Map<LocalDate, Integer> m = scan.volumes.getOrDefault(p.id, Map.of());
            List<MonthCases> months = new ArrayList<>();
            for (int i = 5; i >= 0; i--) months.add(new MonthCases(last.minusMonths(i), m.get(last.minusMonths(i))));
            equipment.add(new Equipment(p.id, p.assetId, p.code, p.name, p.category, p.status, p.placedAt, p.agreementRef, p.minimum,
                    m.get(last), RetailRules.monthsBelow(newestFirst(m, last, 6), p.minimum), p.lastFound, p.lastAuditAt, p.recoveryReason,
                    p.recoveryDue, months, p.version));
        }
        // the audits' counts of the assets the viewer reaches
        Map<String, Object> ap = new HashMap<>();
        ap.put("site", siteId);
        List<AuditLine> audits = cs.sql("""
                        SELECT x.id AS c0, x.audited_at AS c1,
                               (SELECT count(*) FROM site_audit_line l JOIN asset a ON a.id = l.asset_id
                                WHERE l.audit_id = x.id AND l.deleted_at IS NULL AND l.found""" + assetReach(ap) + """
                        ) AS c2,
                               (SELECT count(*) FROM site_audit_line l JOIN asset a ON a.id = l.asset_id
                                WHERE l.audit_id = x.id AND l.deleted_at IS NULL AND NOT l.found""" + assetReach(ap) + """
                        ) AS c3, x.note AS c4 FROM site_audit x
                        WHERE x.site_id = :site AND x.deleted_at IS NULL ORDER BY x.audited_at DESC LIMIT 10""")
                .params(ap)
                .list(r -> new AuditLine((UUID) r.get(0), offset(r.get(1)), ((Number) r.get(2)).intValue(), ((Number) r.get(3)).intValue(), r.getString(4)));
        Map<String, Object> p = new HashMap<>();
        p.put("site", siteId);
        p.put("from", last.minusMonths(11));
        Map<LocalDate, Integer> totals = new HashMap<>();
        cs.sql("""
                        SELECT v.month AS c0, sum(v.cases) AS c1 FROM rtl_volume v JOIN asset a ON a.id = v.asset_id
                        WHERE v.site_id = :site AND v.month >= :from AND v.deleted_at IS NULL""" + assetReach(p) + " GROUP BY v.month")
                .params(p)
                .list(r -> totals.put(date(r.get(0)), ((Number) r.get(1)).intValue()));
        List<MonthCases> months = new ArrayList<>();
        for (int i = 11; i >= 0; i--) months.add(new MonthCases(last.minusMonths(i), totals.get(last.minusMonths(i))));
        return new OutletDetail(o, equipment, audits, months);
    }

    /**
     * {@code PATCH /retail/outlets/{siteId}}: the outlet's profile, made on the first change. 404
     * {@code OUTLET_NOT_FOUND}; 400 {@code DAYS_INVALID}, {@code TEXT_TOO_LONG}, {@code VERSION_REQUIRED} (once it has
     * a profile); 409 {@code VERSION_CONFLICT}.
     */
    @Transactional
    public OutletView updateOutlet(UUID siteId, OutletChange in) {
        require("OUTLET_ASSETS", "Outlet assets");
        if (siteId == null || scan(null, null, null, siteId).outlets.isEmpty()) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Outlet not found", "OUTLET_NOT_FOUND");
        }
        // two first saves of a profile wait on each other
        cs.sql("SELECT id FROM customer_site WHERE id = :id FOR UPDATE").param("id", siteId).list(r -> r.get(0));
        RetailOutlet o = RetailOutlet.query(cs.getEm()).where(RetailOutlet._siteId, siteId).andWhereIsNull(RetailOutlet._deletedAt).execute();
        if (o == null) {
            o = new RetailOutlet();
            o.setId(JavaUtils.genId());
            o.setOrganisationId(CurrentUser.organisationId());
            o.setSiteId(siteId);
        } else {
            lock(o, in == null ? null : in.version());
        }
        if (in != null) {
            if (in.outletType() != null) o.setOutletType(in.outletType());
            if (in.route() != null) {
                String route = RetailRules.text(in.route(), 60);
                if (route != null && route.equalsIgnoreCase(NO_ROUTE)) {
                    throw new ApiError(HttpStatus.BAD_REQUEST, "\"" + NO_ROUTE + "\" stands for no route: leave the route empty instead.", "ROUTE_INVALID");
                }
                o.setRoute(route);
            }
            if (in.salesRep() != null) o.setSalesRep(RetailRules.text(in.salesRep(), 120));
            if (in.auditDays() != null) o.setAuditDays(RetailRules.auditDays(in.auditDays()));
            if (in.note() != null) o.setNote(RetailRules.text(in.note(), 1000));
        }
        cs.save(o);
        cs.flush();
        return scan(null, null, null, siteId).outlets.getFirst();
    }

    // ---- sales volumes (OUTLET_ASSETS)

    /**
     * {@code POST /retail/volumes}: the cases each placed asset sold in a month; a second figure for the same month
     * replaces the first. 400 {@code MONTH_REQUIRED}, {@code DATE_IN_FUTURE}, {@code LINES_REQUIRED}, {@code ITEM_DUPLICATE},
     * {@code CASES_REQUIRED}, {@code CASES_INVALID}, {@code MONTH_INVALID} (the asset was not at the outlet that month),
     * {@code TEXT_TOO_LONG}, {@code VERSION_REQUIRED} (replacing a figure); 404 {@code PLACEMENT_NOT_FOUND}; 409 {@code VERSION_CONFLICT}.
     */
    @Transactional
    public List<VolumeView> recordVolumes(VolumeIn in) {
        require("OUTLET_ASSETS", "Outlet assets");
        if (in == null || in.month() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the month.", "MONTH_REQUIRED");
        LocalDate month = RetailRules.month(in.month());
        LocalDate today = AppTime.today();
        if (month.isAfter(RetailRules.month(today))) throw new ApiError(HttpStatus.BAD_REQUEST, "That month has not come yet.", "DATE_IN_FUTURE");
        List<VolumeLine> lines = in.lines() == null ? List.of() : in.lines().stream().filter(Objects::nonNull).toList();
        if (lines.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Give at least one asset's cases.", "LINES_REQUIRED");
        if (lines.size() > MAX_LINES) throw new ApiError(HttpStatus.BAD_REQUEST, "At most " + MAX_LINES + " lines at a time.", "TOO_MANY_LINES");
        Set<UUID> seen = new HashSet<>();
        for (VolumeLine l : lines) {
            if (l.placementId() == null) throw new ApiError(HttpStatus.NOT_FOUND, "Placement not found", "PLACEMENT_NOT_FOUND");
            if (!seen.add(l.placementId())) throw new ApiError(HttpStatus.BAD_REQUEST, "List each asset once.", "ITEM_DUPLICATE");
        }
        Map<UUID, Object[]> found = placementsInReach(new ArrayList<>(seen), true);
        for (VolumeLine l : lines) {
            Object[] p = found.get(l.placementId());
            if (p == null) throw new ApiError(HttpStatus.NOT_FOUND, "Placement not found", "PLACEMENT_NOT_FOUND", Map.of("placementId", l.placementId()));
            RetailRules.cases(l.cases());
            RetailRules.text(l.note(), 500);
            LocalDate placed = RetailRules.month(localDay((OffsetDateTime) p[2]));
            LocalDate closed = p[3] == null ? null : RetailRules.month(localDay((OffsetDateTime) p[3]));
            if (month.isBefore(placed) || closed != null && month.isAfter(closed)) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "That asset was not at the outlet in that month.", "MONTH_INVALID",
                        Map.of("placementId", l.placementId()));
            }
        }
        List<UUID> ids = new ArrayList<>();
        for (VolumeLine l : lines) {
            Object[] p = found.get(l.placementId());
            SalesVolume v = SalesVolume.query(cs.getEm()).where(SalesVolume._placementId, l.placementId()).andWhere(SalesVolume._month, month)
                    .andWhereIsNull(SalesVolume._deletedAt).execute();
            if (v == null) {
                v = new SalesVolume();
                v.setId(JavaUtils.genId());
                v.setOrganisationId(CurrentUser.organisationId());
                v.setPlacementId(l.placementId());
                v.setSiteId((UUID) p[0]);
                v.setAssetId((UUID) p[1]);
                v.setMonth(month);
            } else lock(v, l.version());
            v.setCases(RetailRules.cases(l.cases()));
            if (Boolean.TRUE.equals(l.clearNote())) v.setNote(null);
            else if (l.note() != null) v.setNote(RetailRules.text(l.note(), 500));
            cs.save(v);
            ids.add(v.getId());
        }
        cs.flush();
        Map<String, Object> p = new HashMap<>();
        p.put("ids", ids);
        return volumeViews(" AND v.id IN (:ids)", p, MAX_LINES);
    }

    /**
     * {@code DELETE /retail/volumes/{id}?version=}: a month's figure entered by mistake, taken away (the month then has
     * no figure, not "nothing sold"). 404 {@code VOLUME_NOT_FOUND}; 400 {@code VERSION_REQUIRED}; 409 {@code VERSION_CONFLICT}.
     */
    @Transactional
    public void deleteVolume(UUID id, Long version) {
        require("OUTLET_ASSETS", "Outlet assets");
        SalesVolume v = id == null ? null : SalesVolume.query(cs.getEm()).where(SalesVolume._id, id).andWhereIsNull(SalesVolume._deletedAt).execute();
        if (v == null || placementsInReach(List.of(v.getPlacementId()), true).isEmpty()) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Figure not found", "VOLUME_NOT_FOUND");
        }
        lock(v, version);
        v.setDeletedAt(AppTime.now());
        cs.save(v);
        cs.flush();
    }

    /** {@code GET /retail/volumes}: the figures of the months [from, to] (default the 12 months to this one), newest first, with the cases by month. */
    public Volumes volumes(UUID siteId, UUID placementId, UUID branchId, LocalDate from, LocalDate to) {
        require("OUTLET_ASSETS", "Outlet assets");
        LocalDate u = to != null ? RetailRules.month(to) : RetailRules.month(AppTime.today());
        LocalDate f = from != null ? RetailRules.month(from) : u.minusMonths(11);
        if (u.isBefore(f)) throw new ApiError(HttpStatus.BAD_REQUEST, "The end comes after the start.", "WINDOW_INVALID");
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder(" AND v.month BETWEEN :from AND :to");
        p.put("from", f);
        p.put("to", u);
        if (siteId != null) {
            w.append(" AND v.site_id = :site");
            p.put("site", siteId);
        }
        if (placementId != null) {
            w.append(" AND v.placement_id = :placement");
            p.put("placement", placementId);
        }
        w.append(siteScope(branchId, p));
        List<VolumeView> rows = volumeViews(w.toString(), p, MAX_ROWS + 1);
        boolean truncated = rows.size() > MAX_ROWS;
        if (truncated) rows = rows.subList(0, MAX_ROWS);
        Map<LocalDate, Integer> byMonth = new TreeMap<>();
        long total = 0;
        for (VolumeView v : rows) {
            byMonth.merge(v.month(), v.cases(), Integer::sum);
            total += v.cases();
        }
        return new Volumes(total, byMonth.entrySet().stream().map(e -> new MonthCases(e.getKey(), e.getValue())).toList(), truncated, rows);
    }

    // ---- field audits (FIELD_AUDITS)

    /** {@code GET /retail/audit-plan}: outlets with equipment due an audit within {@code days} (default 14, at most 90), by route. */
    public AuditPlan auditPlan(UUID branchId, String route, Integer days) {
        require("FIELD_AUDITS", "Field audits");
        int ahead = days == null ? 14 : days;
        if (ahead < 0 || ahead > 90) throw new ApiError(HttpStatus.BAD_REQUEST, "Between 0 and 90 days ahead.", "DAYS_INVALID");
        LocalDate today = AppTime.today();
        LocalDate until = today.plusDays(ahead);
        Scan scan = scan(branchId, route, null, null);
        int dueNow = 0;
        int dueSoon = 0;
        int never = 0;
        Map<String, List<OutletView>> byRoute = new TreeMap<>(Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER));
        for (OutletView o : scan.outlets) {
            if (o.equipment() == 0 || o.auditDue() == null || o.auditDue().isAfter(until)) continue;
            if (o.auditDue().isAfter(today)) dueSoon++;
            else dueNow++;
            if (o.lastAuditAt() == null) never++;
            byRoute.computeIfAbsent(o.route(), k -> new ArrayList<>()).add(o);
        }
        List<RouteStops> routes = byRoute.entrySet().stream().map(e -> {
            List<OutletView> stops = e.getValue().stream().sorted(Comparator.comparing(OutletView::auditDue).thenComparing(OutletView::name)).toList();
            return new RouteStops(e.getKey(), stops.size(), stops);
        }).toList();
        return new AuditPlan(until, dueNow, dueSoon, never, routes);
    }

    /** {@code GET /retail/audits/summary}: what the audits in [from, to] (default the last six months) found, by month and route. */
    public AuditSummary auditSummary(UUID branchId, LocalDate from, LocalDate to) {
        require("FIELD_AUDITS", "Field audits");
        LocalDate today = AppTime.today();
        LocalDate u = to != null ? to : today;
        LocalDate f = from != null ? from : RetailRules.month(u).minusMonths(5);
        if (u.isBefore(f)) throw new ApiError(HttpStatus.BAD_REQUEST, "The end comes after the start.", "WINDOW_INVALID");
        if (f.isBefore(u.minusMonths(24))) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 24 months at a time.", "WINDOW_TOO_LONG");
        Map<String, Object> p = new HashMap<>();
        p.put("since", AppTime.startOf(f));
        p.put("until", AppTime.startOf(u.plusDays(1)));
        record Line(LocalDate month, UUID audit, UUID site, boolean found, String route) {
        }
        List<Line> lines = cs.sql("""
                        SELECT x.audited_at AS c0, x.id AS c1, x.site_id AS c2, l.found AS c3, o.route AS c4
                        FROM site_audit x JOIN site_audit_line l ON l.audit_id = x.id AND l.deleted_at IS NULL
                          JOIN asset a ON a.id = l.asset_id JOIN customer_site s ON s.id = x.site_id
                          LEFT JOIN rtl_outlet o ON o.site_id = s.id AND o.deleted_at IS NULL
                        WHERE x.deleted_at IS NULL AND s.deleted_at IS NULL AND s.sector_code = 'RETAIL'
                          AND x.audited_at >= :since AND x.audited_at < :until""" + siteScope(branchId, p) + assetReach(p))
                .params(p)
                .list(r -> new Line(RetailRules.month(localDay(offset(r.get(0)))), (UUID) r.get(1), (UUID) r.get(2), Boolean.TRUE.equals(r.get(3)),
                        r.getString(4)));
        Set<UUID> audits = new HashSet<>();
        Set<UUID> outlets = new HashSet<>();
        int found = 0;
        Map<LocalDate, int[]> months = new TreeMap<>();
        Map<LocalDate, Set<UUID>> monthAudits = new HashMap<>();
        Map<String, int[]> routes = new TreeMap<>(Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER));
        Map<String, Set<UUID>> routeSites = new TreeMap<>(Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER));
        for (Line l : lines) {
            audits.add(l.audit());
            outlets.add(l.site());
            if (l.found()) found++;
            int[] m = months.computeIfAbsent(l.month(), k -> new int[2]);
            m[l.found() ? 0 : 1]++;
            monthAudits.computeIfAbsent(l.month(), k -> new HashSet<>()).add(l.audit());
            int[] r = routes.computeIfAbsent(l.route(), k -> new int[2]);
            r[l.found() ? 0 : 1]++;
            routeSites.computeIfAbsent(l.route(), k -> new HashSet<>()).add(l.site());
        }
        Scan scan = scan(branchId, null, null, null);
        int dueNow = 0;
        int never = 0;
        Map<String, int[]> outletsByRoute = new TreeMap<>(Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER));
        for (OutletView o : scan.outlets) {
            if (o.equipment() == 0) continue;
            int[] c = outletsByRoute.computeIfAbsent(o.route(), k -> new int[2]);
            c[0]++;
            if (o.flags().contains(OutletFlag.AUDIT_DUE)) {
                dueNow++;
                c[1]++;
            }
            if (o.lastAuditAt() == null) never++;
            routes.computeIfAbsent(o.route(), k -> new int[2]);
        }
        List<AuditMonth> byMonth = months.entrySet().stream()
                .map(e -> new AuditMonth(e.getKey(), monthAudits.get(e.getKey()).size(), e.getValue()[0], e.getValue()[1])).toList();
        List<AuditRoute> byRoute = routes.entrySet().stream().map(e -> {
            int[] c = outletsByRoute.getOrDefault(e.getKey(), new int[2]);
            int[] r = e.getValue();
            return new AuditRoute(e.getKey(), c[0], routeSites.getOrDefault(e.getKey(), Set.of()).size(), c[1], r[0], r[1],
                    RetailRules.percent(r[0], r[0] + r[1]));
        }).toList();
        return new AuditSummary(f, u, audits.size(), outlets.size(), lines.size(), found, lines.size() - found, RetailRules.percent(found, lines.size()),
                dueNow, never, byMonth, byRoute);
    }

    // ---- recovery (RECOVERY)

    /** {@code GET /retail/recovery}: the assets to bring back (by a reason when asked), the recoveries asked for, the last 12 months' outcomes. */
    public Recovery recovery(UUID branchId, RecoveryReason reason) {
        require("RECOVERY", "Recovery");
        Scan scan = scan(branchId, null, null, null);
        LocalDate today = AppTime.today();
        LocalDate last = RetailRules.lastMonth(today);
        Map<RecoveryReason, Integer> byReason = new EnumMap<>(RecoveryReason.class);
        List<Candidate> candidates = new ArrayList<>();
        List<OpenRecovery> requested = new ArrayList<>();
        int all = 0;
        int overdue = 0;
        for (OutletView o : scan.outlets) {
            for (Placed p : scan.placed.getOrDefault(o.siteId(), List.of())) {
                if ("RECOVERY_REQUESTED".equals(p.status)) {
                    int late = RetailRules.daysOverdue(p.recoveryDue, today);
                    if (late > 0) overdue++;
                    requested.add(new OpenRecovery(p.id, o.siteId(), o.code(), o.name(), o.route(), p.assetId, p.code, p.name, p.recoveryReason,
                            p.recoveryDue, late, p.version, o.branchId(), o.branchName()));
                    continue;
                }
                List<Integer> three = newestFirst(scan.volumes.getOrDefault(p.id, Map.of()), last, RetailRules.MONTHS_BELOW);
                Set<RecoveryReason> reasons = RetailRules.reasons(p.lastFound, three, p.minimum);
                if (reasons.isEmpty()) continue;
                all++;
                reasons.forEach(r -> byReason.merge(r, 1, Integer::sum));
                if (reason != null && !reasons.contains(reason)) continue;
                candidates.add(new Candidate(p.id, o.siteId(), o.code(), o.name(), o.route(), p.assetId, p.code, p.name, reasons,
                        RetailRules.monthsBelow(three, p.minimum), p.minimum, three, p.lastFound, p.lastAuditAt, p.placedAt, p.version, o.branchId(),
                        o.branchName()));
            }
        }
        requested.sort(Comparator.comparing(OpenRecovery::daysOverdue).reversed().thenComparing(OpenRecovery::siteName));
        Map<String, Object> p = new HashMap<>();
        p.put("since", AppTime.startOf(today.minusMonths(12)));
        int[] outcome = new int[2];
        Map<String, BigDecimal> lostValue = new TreeMap<>();
        cs.sql("""
                        SELECT p.status AS c0, a.acquisition_cost AS c1, a.currency AS c2
                        FROM site_placement p JOIN customer_site s ON s.id = p.site_id JOIN asset a ON a.id = p.asset_id
                        WHERE p.deleted_at IS NULL AND s.deleted_at IS NULL AND s.sector_code = 'RETAIL' AND p.status IN ('RECOVERED', 'LOST')
                          AND p.closed_at >= :since""" + siteScope(branchId, p) + assetReach(p))
                .params(p)
                .list(r -> {
                    if ("RECOVERED".equals(r.getString(0))) {
                        outcome[0]++;
                    } else {
                        outcome[1]++;
                        if (r.get(1) != null) lostValue.merge(r.getString(2) == null ? "GHS" : r.getString(2), (BigDecimal) r.get(1), BigDecimal::add);
                    }
                    return null;
                });
        return new Recovery(all, byReason, requested.size(), overdue, outcome[0], outcome[1], lostValue, scan.truncated, candidates, requested);
    }

    /**
     * {@code POST /retail/recovery/requests}: ask for these assets back, all for one reason and by one day. 400
     * {@code ITEMS_REQUIRED}, {@code TOO_MANY_LINES}, {@code ITEM_DUPLICATE}, {@code REASON_REQUIRED}, {@code DATE_IN_PAST},
     * {@code TEXT_TOO_LONG}, {@code VERSION_REQUIRED}; 404 {@code PLACEMENT_NOT_FOUND}; 409 {@code PLACEMENT_CLOSED} (not placed),
     * {@code VERSION_CONFLICT}.
     */
    @Transactional
    public List<SiteService.PlacementView> requestRecovery(RecoveryIn in) {
        require("RECOVERY", "Recovery");
        List<RecoveryItem> items = in == null || in.placements() == null ? List.of()
                : in.placements().stream().filter(x -> x != null && x.placementId() != null).toList();
        List<UUID> ids = items.stream().map(RecoveryItem::placementId).toList();
        if (ids.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the assets to bring back.", "ITEMS_REQUIRED");
        if (ids.size() > 200) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 200 at a time.", "TOO_MANY_LINES");
        if (new HashSet<>(ids).size() != ids.size()) throw new ApiError(HttpStatus.BAD_REQUEST, "List each asset once.", "ITEM_DUPLICATE");
        Map<UUID, Object[]> found = placementsInReach(ids, true);
        for (RecoveryItem item : items) {
            UUID id = item.placementId();
            Object[] p = found.get(id);
            if (p == null) throw new ApiError(HttpStatus.NOT_FOUND, "Placement not found", "PLACEMENT_NOT_FOUND", Map.of("placementId", id));
            if (item.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
            if (item.version() != (long) p[5]) {
                throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT", Map.of("placementId", id));
            }
            if (!"PLACED".equals(p[4])) {
                throw new ApiError(HttpStatus.CONFLICT, "This placement is " + p[4].toString().toLowerCase(Locale.ROOT).replace('_', ' ') + ".",
                        "PLACEMENT_CLOSED", Map.of("placementId", id));
            }
        }
        String reason = RetailRules.text(in.reason(), 500);
        if (reason == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Say why the assets are to come back.", "REASON_REQUIRED");
        if (in.dueDate() != null && in.dueDate().isBefore(AppTime.today())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The day to bring them back has passed.", "DATE_IN_PAST");
        }
        List<SiteService.PlacementView> out = new ArrayList<>();
        for (UUID id : ids) out.add(sites.requestRecovery(id, new SiteService.RecoveryRequest(reason, in.dueDate())));
        return out;
    }

    // ---- reading

    /** A placed asset of an outlet, as read for the views. */
    private record Placed(UUID id, UUID siteId, UUID assetId, String code, String name, String category, String status, OffsetDateTime placedAt,
                          String agreementRef, Integer minimum, Boolean lastFound, OffsetDateTime lastAuditAt, String recoveryReason,
                          LocalDate recoveryDue, long version) {
    }

    /** The outlets in reach, their open placements the viewer reaches, and those placements' figures of the last six full months. */
    private record Scan(List<OutletView> outlets, boolean truncated, Map<UUID, List<Placed>> placed, Map<UUID, Map<LocalDate, Integer>> volumes) {
    }

    private Scan scan(UUID branchId, String route, String q, UUID siteId) {
        Map<String, Object> p = new HashMap<>();
        StringBuilder w = new StringBuilder(siteScope(branchId, p));
        if (siteId != null) {
            w.append(" AND s.id = :site");
            p.put("site", siteId);
        }
        if (route != null && route.strip().equalsIgnoreCase(NO_ROUTE)) {
            w.append(" AND o.route IS NULL");
        } else if (route != null && !route.isBlank()) {
            w.append(" AND upper(o.route) = upper(:route)");
            p.put("route", route.strip());
        }
        if (q != null && !q.isBlank()) {
            w.append(" AND (s.code ILIKE :q OR s.name ILIKE :q OR o.sales_rep ILIKE :q)");
            p.put("q", "%" + q.strip().replace("\\", "").replace("%", "").replace("_", "") + "%");
        }
        String from = """
                FROM customer_site s LEFT JOIN rtl_outlet o ON o.site_id = s.id AND o.deleted_at IS NULL
                WHERE s.deleted_at IS NULL AND s.sector_code = 'RETAIL'""" + w;
        record Site(UUID id, String code, String name, String status, UUID branchId, String branchName, String customer, String address,
                    String contactName, String contactPhone, BigDecimal lat, BigDecimal lng, boolean profiled, RetailOutlet.OutletType type,
                    String route, String rep, int auditDays, String note, Long version, OffsetDateTime lastAudit) {
        }
        List<Site> rows = cs.sql("""
                        SELECT s.id AS c0, s.code AS c1, s.name AS c2, s.status AS c3, s.branch_id AS c4,
                               (SELECT b.name FROM branch b WHERE b.id = s.branch_id) AS c5,
                               (SELECT t.name FROM third_party t WHERE t.id = s.third_party_id) AS c6,
                               s.address AS c7, s.contact_name AS c8, s.contact_phone AS c9, s.lat AS c10, s.lng AS c11,
                               o.id AS c12, o.outlet_type AS c13, o.route AS c14, o.sales_rep AS c15, o.audit_days AS c16, o.note AS c17, o.version AS c18,
                               (SELECT max(x.audited_at) FROM site_audit x WHERE x.site_id = s.id AND x.deleted_at IS NULL) AS c19
                        """ + from + " ORDER BY s.name, s.id LIMIT " + (MAX_ROWS + 1))
                .params(p)
                .list(r -> new Site((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), (UUID) r.get(4), r.getString(5), r.getString(6),
                        r.getString(7), r.getString(8), r.getString(9), (BigDecimal) r.get(10), (BigDecimal) r.get(11), r.get(12) != null,
                        r.get(13) == null ? RetailOutlet.OutletType.SHOP : RetailOutlet.OutletType.valueOf(r.getString(13)), r.getString(14),
                        r.getString(15), r.get(16) == null ? DEFAULT_AUDIT_DAYS : ((Number) r.get(16)).intValue(), r.getString(17),
                        r.get(18) == null ? null : ((Number) r.get(18)).longValue(), r.get(19) == null ? null : offset(r.get(19))));
        boolean truncated = rows.size() > MAX_ROWS;
        if (truncated) rows = rows.subList(0, MAX_ROWS);
        Set<UUID> ids = new HashSet<>();
        rows.forEach(s -> ids.add(s.id()));
        // the open placements of those outlets whose assets the viewer reaches
        Map<UUID, List<Placed>> placed = new HashMap<>();
        Map<UUID, Map<LocalDate, Integer>> volumes = new HashMap<>();
        if (!rows.isEmpty()) {
            Map<String, Object> pp = new HashMap<>(p);
            String reach = assetReach(pp);
            cs.sql("""
                            SELECT pl.id AS c0, pl.site_id AS c1, pl.asset_id AS c2, a.code AS c3, a.name AS c4,
                                   (SELECT c.name FROM asset_category c WHERE c.id = a.category_id) AS c5, pl.status AS c6, pl.placed_at AS c7,
                                   pl.agreement_ref AS c8, a.attributes ->> 'min_monthly_volume' AS c9, pl.last_found AS c10, pl.last_audit_at AS c11,
                                   pl.recovery_reason AS c12, pl.recovery_due AS c13, pl.version AS c14
                            FROM site_placement pl JOIN asset a ON a.id = pl.asset_id
                            WHERE pl.deleted_at IS NULL AND pl.status IN ('PLACED', 'RECOVERY_REQUESTED')
                              AND pl.site_id IN (SELECT s.id\s""" + from + ")" + reach + " ORDER BY pl.placed_at, pl.id")
                    .params(pp)
                    .list(r -> {
                        UUID site = (UUID) r.get(1);
                        if (!ids.contains(site)) return null;
                        placed.computeIfAbsent(site, k -> new ArrayList<>()).add(new Placed((UUID) r.get(0), site, (UUID) r.get(2), r.getString(3),
                                r.getString(4), r.getString(5), r.getString(6), offset(r.get(7)), r.getString(8), RetailRules.integer(r.getString(9)),
                                (Boolean) r.get(10), r.get(11) == null ? null : offset(r.get(11)), r.getString(12), date(r.get(13)),
                                ((Number) r.get(14)).longValue()));
                        return null;
                    });
            LocalDate last = RetailRules.lastMonth(AppTime.today());
            pp.put("vfrom", last.minusMonths(5));
            pp.put("vto", last);
            cs.sql("""
                            SELECT v.placement_id AS c0, v.month AS c1, v.cases AS c2
                            FROM rtl_volume v JOIN site_placement pl ON pl.id = v.placement_id JOIN asset a ON a.id = pl.asset_id
                            WHERE v.deleted_at IS NULL AND v.month BETWEEN :vfrom AND :vto AND pl.deleted_at IS NULL
                              AND pl.status IN ('PLACED', 'RECOVERY_REQUESTED') AND pl.site_id IN (SELECT s.id\s""" + from + ")" + reach)
                    .params(pp)
                    .list(r -> volumes.computeIfAbsent((UUID) r.get(0), k -> new HashMap<>()).put(date(r.get(1)), ((Number) r.get(2)).intValue()));
        }
        LocalDate today = AppTime.today();
        LocalDate last = RetailRules.lastMonth(today);
        List<OutletView> outlets = new ArrayList<>();
        for (Site s : rows) {
            List<Placed> here = placed.getOrDefault(s.id(), List.of());
            int notFound = 0;
            int below = 0;
            int open = 0;
            int cases = 0;
            LocalDate first = null;
            for (Placed x : here) {
                if (Boolean.FALSE.equals(x.lastFound())) notFound++;
                Integer lastCases = volumes.getOrDefault(x.id(), Map.of()).get(last);
                if (RetailRules.below(lastCases, x.minimum())) below++;
                if (lastCases != null) cases += lastCases;
                if ("RECOVERY_REQUESTED".equals(x.status())) open++;
                LocalDate placedOn = localDay(x.placedAt());
                if (first == null || placedOn.isBefore(first)) first = placedOn;
            }
            LocalDate due = here.isEmpty() ? null : RetailRules.auditDue(s.lastAudit() == null ? null : localDay(s.lastAudit()), first, s.auditDays());
            outlets.add(new OutletView(s.id(), s.code(), s.name(), s.status(), s.branchId(), s.branchName(), s.customer(), s.address(), s.contactName(),
                    s.contactPhone(), s.lat(), s.lng(), s.profiled(), s.type(), s.route(), s.rep(), s.auditDays(), s.note(), here.size(), notFound, below,
                    open, cases, s.lastAudit(), due, RetailRules.daysOverdue(due, today),
                    RetailRules.flags(here.size(), due, today, notFound, below, open), s.version()));
        }
        return new Scan(outlets, truncated, placed, volumes);
    }

    /** site id, asset id, placed at, closed at, status of each placement of a RETAIL outlet in reach whose asset the viewer reaches. */
    private Map<UUID, Object[]> placementsInReach(List<UUID> ids, boolean lock) {
        Map<String, Object> p = new HashMap<>();
        p.put("ids", ids);
        Map<UUID, Object[]> out = new HashMap<>();
        // a write locks the placements first, so two first figures for one month (or two requests) wait on each other
        cs.sql("""
                        SELECT pl.id AS c0, pl.site_id AS c1, pl.asset_id AS c2, pl.placed_at AS c3, pl.closed_at AS c4, pl.status AS c5, pl.version AS c6
                        FROM site_placement pl JOIN customer_site s ON s.id = pl.site_id JOIN asset a ON a.id = pl.asset_id
                        WHERE pl.id IN (:ids) AND pl.deleted_at IS NULL AND s.deleted_at IS NULL AND s.sector_code = 'RETAIL'"""
                        + siteScope(null, p) + assetReach(p) + " ORDER BY pl.id" + (lock ? " FOR UPDATE OF pl" : ""))
                .params(p)
                .list(r -> out.put((UUID) r.get(0), new Object[]{r.get(1), r.get(2), offset(r.get(3)), r.get(4) == null ? null : offset(r.get(4)),
                        r.getString(5), ((Number) r.get(6)).longValue()}));
        return out;
    }

    private List<VolumeView> volumeViews(String where, Map<String, Object> p, int limit) {
        return cs.sql("""
                        SELECT v.id AS c0, v.placement_id AS c1, v.site_id AS c2, s.code AS c3, s.name AS c4, v.asset_id AS c5, a.code AS c6, a.name AS c7,
                               v.month AS c8, v.cases AS c9, a.attributes ->> 'min_monthly_volume' AS c10, v.note AS c11,
                               coalesce(v.updated_by, v.created_by) AS c12, v.version AS c13
                        FROM rtl_volume v JOIN customer_site s ON s.id = v.site_id JOIN asset a ON a.id = v.asset_id
                        LEFT JOIN rtl_outlet o ON o.site_id = s.id AND o.deleted_at IS NULL
                        WHERE v.deleted_at IS NULL AND s.deleted_at IS NULL AND s.sector_code = 'RETAIL'""" + where + assetReach(p)
                        + " ORDER BY v.month DESC, s.name, a.code, v.id LIMIT " + limit)
                .params(p)
                .list(r -> {
                    Integer min = RetailRules.integer(r.getString(10));
                    int cases = ((Number) r.get(9)).intValue();
                    return new VolumeView((UUID) r.get(0), (UUID) r.get(1), (UUID) r.get(2), r.getString(3), r.getString(4), (UUID) r.get(5),
                            r.getString(6), r.getString(7), date(r.get(8)), cases, min, RetailRules.below(cases, min), r.getString(11), r.getString(12),
                            ((Number) r.get(13)).longValue());
                });
    }

    /** The figures of {@code count} months back from {@code newest}, newest first (null: none). */
    private static List<Integer> newestFirst(Map<LocalDate, Integer> byMonth, LocalDate newest, int count) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < count; i++) out.add(byMonth.get(newest.minusMonths(i)));
        return out;
    }

    // ---- scope

    /** The outlet filter (on {@code s}): the branches in reach, narrowed to a branch and those below, and the RETAIL sector in reach. */
    private String siteScope(UUID branchId, Map<String, Object> p) {
        StringBuilder w = new StringBuilder();
        List<UUID> in = within(branchId);
        if (in != null) {
            if (in.isEmpty()) return " AND false";
            w.append(" AND s.branch_id IN (:branches)");
            p.put("branches", in);
        }
        if (!sectorSeen()) w.append(" AND false");
        return w.toString();
    }

    /** The asset filter (on {@code a}): placed assets out of the viewer's branches or sectors are left out. */
    private String assetReach(Map<String, Object> p) {
        StringBuilder w = new StringBuilder();
        BranchScope reach = access.scope();
        if (!reach.all()) {
            List<UUID> ids = branches.reachableIds(reach);
            if (ids.isEmpty()) return " AND false";
            p.put("assetBranches", ids);
            w.append(" AND a.branch_id IN (:assetBranches)");
        }
        var sectors = access.sectorScope();
        if (!sectors.all()) {
            List<String> codes = sectors.filter(sectors.codes());
            if (codes.isEmpty()) return " AND false";
            p.put("assetSectors", codes);
            w.append(" AND a.sector_code IN (:assetSectors)");
        }
        return w.toString();
    }

    private List<UUID> within(UUID branchId) {
        BranchScope reach = access.scope();
        List<UUID> within = reach.all() ? null : branches.reachableIds(reach);
        if (branchId != null) {
            String path = branches.getReachable(branchId).getPath();
            List<UUID> subtree = cs.sql("SELECT id FROM branch WHERE organisation_id = :org AND path <@ CAST(:path AS ltree)")
                    .param("org", CurrentUser.organisationId()).param("path", path).list(r -> (UUID) r.get(0));
            within = within == null ? subtree : subtree.stream().filter(within::contains).toList();
        }
        return within;
    }

    private boolean sectorSeen() {
        var sectors = access.sectorScope();
        return sectors.all() || sectors.codes().contains(SECTOR);
    }

    // ---- helpers

    private void require(String feature, String name) {
        if (!features.enabled(feature)) {
            throw new ApiError(HttpStatus.NOT_FOUND, "This is not part of this organisation's sectors (" + name + ").", "FEATURE_NOT_ENABLED");
        }
    }

    private void lock(com.pointregister.entities.BaseModel row, Long version) {
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(row, LockModeType.PESSIMISTIC_WRITE);
        if (version != row.getVersion()) throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
    }

    private static LocalDate localDay(OffsetDateTime t) {
        return t.atZoneSameInstant(AppTime.ZONE).toLocalDate();
    }

    private static LocalDate date(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDate d) return d;
        if (v instanceof java.sql.Date d) return d.toLocalDate();
        return LocalDate.parse(String.valueOf(v));
    }

    private static OffsetDateTime offset(Object v) {
        if (v instanceof OffsetDateTime o) return o;
        if (v instanceof java.time.Instant i) return i.atOffset(ZoneOffset.UTC);
        if (v instanceof java.sql.Timestamp ts) return ts.toInstant().atOffset(ZoneOffset.UTC);
        return OffsetDateTime.parse(String.valueOf(v));
    }
}
