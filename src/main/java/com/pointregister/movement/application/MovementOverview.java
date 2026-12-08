package com.pointregister.movement.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.access.application.SectorScope;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.factory.Row;
import com.pointregister.movement.domain.Movement;
import com.pointregister.movement.domain.MovementItem;
import com.pointregister.movement.domain.MovementRules;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.domain.Branch;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.CurrentUser;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * The movements overview, for the organisation or one branch with the branches below it: what is away from its
 * place now (or at the end of a past day, rebuilt from the movements' own dates), by branch, route, age and third
 * party, the overdue ones, the open exceptions and the weekly trend. Only what the person reaches is counted.
 * <p>
 * An asset is away from the moment it is dispatched until it is received, its shortage resolved, or its disposal
 * completed. "As at" a past day uses the expected dates as they stood at the end of that day (an extension made later
 * is undone from the movement's steps). Values are of assets that may be in different currencies: {@code value} adds
 * them as one (kept for older clients), {@code byCurrency} keeps them apart.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class MovementOverview {
    private static final int TOP = 10;
    private static final int TREND_WEEKS = 12;

    /** {@code value}: every currency added as one; {@code byCurrency}: the value in each currency. */
    public record Amount(long assets, BigDecimal value, Map<String, BigDecimal> byCurrency) {
        static Amount of(Row r, String count, String value) {
            return new Amount(r.longValue(count), Objects.requireNonNullElse(r.getBigDecimal(value), BigDecimal.ZERO), new TreeMap<>());
        }

        static Amount none() {
            return new Amount(0, BigDecimal.ZERO, new TreeMap<>());
        }
    }

    /** {@code overdueReturns}: the overdue movements that are third parties' returns (part of {@code overdue}). */
    public record Totals(Amount away, Amount inTransit, Amount withThirdParties, Amount leavingOrganisation, long overdue,
                         long overdueReturns, long expectedToday, long openExceptions, long shortOrDamagedThisMonth) {
    }

    /** One branch with what is away from it (as origin), and the same rolled up through the branches below it. */
    public record BranchRow(UUID branchId, String name, UUID parentId, int depth, Amount own, Amount rolledUp) {
    }

    public record RouteRow(UUID fromBranchId, String fromBranchName, UUID toBranchId, String toBranchName, long movements,
                           long assets, double averageDaysInTransit) {
    }

    public record AgeBand(String band, long movements) {
    }

    public record ThirdPartyRow(UUID thirdPartyId, String name, long assets, BigDecimal value, Map<String, BigDecimal> byCurrency) {
    }

    public record WeekRow(LocalDate weekStarting, long started, long completed) {
    }

    public record Overview(String level, UUID branchId, LocalDate asAt, Totals totals, List<BranchRow> byBranch,
                           List<RouteRow> byRoute, List<AgeBand> byAge, List<MovementService.MovementSummaryView> topOverdue,
                           List<ThirdPartyRow> topThirdParties, List<WeekRow> trend) {
    }

    public record ExceptionView(UUID itemId, UUID movementId, String movementNumber, Movement.Type type, UUID assetId,
                                String assetCode, String assetName, MovementItem.Difference difference, String note,
                                OffsetDateTime reportedAt, UUID fromBranchId, UUID toBranchId, BigDecimal value) {
    }

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final MovementService movements;
    private final AssetPort assets;

    public MovementOverview(CrudService cs, AccessService access, BranchService branches, MovementService movements,
                            AssetPort assets) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.movements = movements;
        this.assets = assets;
    }

    /** The movements' tiles on the dashboard: what is away now, what is overdue, and the latest movements. */
    public record DashboardTiles(Amount inTransit, Amount withThirdParties, Amount leavingOrganisation, long overdue,
                                 long expectedToday, long openExceptions, List<MovementService.MovementSummaryView> recent) {
    }

    /**
     * The dashboard's movement tiles for the organisation, or one branch and those below it ({@code branchId}), within
     * the person's reach: the same figures as {@link #overview}'s totals, and the {@code recent} movements requested
     * last (most 10).
     */
    public DashboardTiles dashboard(UUID branchId) {
        return dashboard(branchId, null);
    }

    /** The same for one sector ({@code sector} a code; null: every sector in reach). */
    public DashboardTiles dashboard(UUID branchId, String sector) {
        Scope s = scope(branchId, sector, null);
        Totals t = totals(s, MovementService.today());
        var q = cs.sql("SELECT DISTINCT m.id, m.requested_at" + s.from() + " ORDER BY m.requested_at DESC, m.id DESC LIMIT " + TOP);
        q.params(s.params());
        List<UUID> ids = q.list(r -> (UUID) r.get(0));
        Map<UUID, Movement> byId = new HashMap<>();
        if (!ids.isEmpty()) Movement.query(cs.getEm()).whereIn(Movement._id, ids).list().forEach(m -> byId.put(m.getId(), m));
        List<MovementService.MovementSummaryView> recent = movements.summaries(ids.stream().map(byId::get).filter(Objects::nonNull).toList());
        return new DashboardTiles(t.inTransit(), t.withThirdParties(), t.leavingOrganisation(), t.overdue(), t.expectedToday(),
                t.openExceptions(), recent);
    }

    public Overview overview(String level, UUID branchId, LocalDate asAt) {
        return overview(level, branchId, asAt, null);
    }

    /** The overview of one sector's assets ({@code sector} a code; null: every sector in reach). */
    public Overview overview(String level, UUID branchId, LocalDate asAt, String sector) {
        boolean branchLevel = "branch".equalsIgnoreCase(level);
        if (!branchLevel && !"organisation".equalsIgnoreCase(level)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The level is organisation or branch.", "LEVEL_INVALID");
        }
        if (branchLevel && branchId == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the branch.", "BRANCH_REQUIRED");
        if (!branchLevel && branchId != null) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A branch is chosen only with level=branch.", "LEVEL_INVALID");
        }
        LocalDate today = MovementService.today();
        if (asAt != null && asAt.isAfter(today)) throw new ApiError(HttpStatus.BAD_REQUEST, "The date cannot be in the future.", "DATE_INVALID");
        LocalDate day = asAt == null ? today : asAt;
        Scope s = scope(branchLevel ? branchId : null, sector, asAt == null ? null : endOf(day));

        Totals totals = totals(s, day);
        List<BranchRow> byBranch = byBranch(s, branchLevel ? branchId : null);
        List<RouteRow> byRoute = byRoute(s, day);
        List<AgeBand> byAge = byAge(s, day);
        List<MovementService.MovementSummaryView> overdue = topOverdue(s, day);
        List<ThirdPartyRow> parties = topThirdParties(s);
        List<WeekRow> trend = trend(s, day);
        return new Overview(branchLevel ? "branch" : "organisation", branchId, asAt, totals, byBranch, byRoute, byAge, overdue,
                parties, trend);
    }

    /** Open differences, oldest first, within reach (and under the branch, as origin or destination). */
    public PagedResult<ExceptionView> exceptions(UUID branchId, Pageable pageable) {
        return exceptions(branchId, null, pageable);
    }

    /** The same for one sector's assets. */
    public PagedResult<ExceptionView> exceptions(UUID branchId, String sector, Pageable pageable) {
        Scope s = scope(branchId, sector, null);
        var q = cs.sql("SELECT i.id, i.movement_id, m.number, m.type, i.asset_id, i.difference, i.difference_note, i.reported_at,"
                + " m.from_branch_id, m.to_branch_id, i.value" + s.from()
                + " AND i.difference IS NOT NULL AND i.resolution IS NULL ORDER BY i.reported_at, i.id");
        q.params(s.params());
        PagedResult<Row> page = Pagination.nativePage(q, pageable, r -> r);
        Map<UUID, AssetPort.AssetInfo> info = assets.read(page.pageResult().stream().map(r -> (UUID) r.get(4)).toList());
        List<ExceptionView> views = page.pageResult().stream().map(r -> {
            AssetPort.AssetInfo a = info.get((UUID) r.get(4));
            return new ExceptionView((UUID) r.get(0), (UUID) r.get(1), r.getString(2), Movement.Type.valueOf(r.getString(3)),
                    (UUID) r.get(4), a == null ? null : a.code(), a == null ? null : a.name(),
                    MovementItem.Difference.valueOf(r.getString(5)), r.getString(6), r.getOffsetDateTime(7), (UUID) r.get(8),
                    (UUID) r.get(9), r.getBigDecimal(10));
        }).toList();
        return Pagination.withContent(page, views);
    }

    // ---- the parts

    private Totals totals(Scope s, LocalDate day) {
        OffsetDateTime monthStart = day.withDayOfMonth(1).atStartOfDay().atOffset(ZoneOffset.UTC);
        var q = cs.sql("SELECT"
                + " count(*) FILTER (WHERE " + s.away() + ") AS away_n,"
                + " sum(i.value) FILTER (WHERE " + s.away() + ") AS away_v,"
                + " count(*) FILTER (WHERE " + s.away() + " AND m.type IN ('WITHIN_BRANCH', 'BRANCH_TO_BRANCH')) AS transit_n,"
                + " sum(i.value) FILTER (WHERE " + s.away() + " AND m.type IN ('WITHIN_BRANCH', 'BRANCH_TO_BRANCH')) AS transit_v,"
                + " count(*) FILTER (WHERE " + s.away() + " AND m.type = 'THIRD_PARTY') AS party_n,"
                + " sum(i.value) FILTER (WHERE " + s.away() + " AND m.type = 'THIRD_PARTY') AS party_v,"
                + " count(*) FILTER (WHERE " + s.away() + " AND m.type = 'DISPOSAL') AS leaving_n,"
                + " sum(i.value) FILTER (WHERE " + s.away() + " AND m.type = 'DISPOSAL') AS leaving_v,"
                + " count(DISTINCT m.id) FILTER (WHERE " + s.away() + " AND " + s.expected() + " < :day AND (i.reported_at IS NULL OR i.reported_at >= :end)) AS overdue_n,"
                + " count(DISTINCT m.id) FILTER (WHERE " + s.away() + " AND m.type = 'THIRD_PARTY' AND " + s.expected() + " < :day"
                + " AND (i.reported_at IS NULL OR i.reported_at >= :end)) AS returns_n,"
                + " count(DISTINCT m.id) FILTER (WHERE " + s.away() + " AND " + s.expected() + " = :day) AS today_n,"
                + " count(*) FILTER (WHERE i.difference IS NOT NULL AND i.reported_at < :end"
                + " AND (i.resolved_at IS NULL OR i.resolved_at >= :end)) AS exceptions_n,"
                + " count(*) FILTER (WHERE i.difference IS NOT NULL AND i.reported_at >= :monthStart AND i.reported_at < :end) AS month_n"
                + s.from());
        q.params(s.params());
        q.param("day", day).param("monthStart", monthStart);
        Row r = q.first(x -> x).orElseThrow();
        Amount away = Amount.of(r, "away_n", "away_v"), transit = Amount.of(r, "transit_n", "transit_v"),
                party = Amount.of(r, "party_n", "party_v"), leaving = Amount.of(r, "leaving_n", "leaving_v");
        var c = cs.sql("SELECT " + CURRENCY + " AS cur,"
                + " sum(i.value) AS away_v,"
                + " sum(i.value) FILTER (WHERE m.type IN ('WITHIN_BRANCH', 'BRANCH_TO_BRANCH')) AS transit_v,"
                + " sum(i.value) FILTER (WHERE m.type = 'THIRD_PARTY') AS party_v,"
                + " sum(i.value) FILTER (WHERE m.type = 'DISPOSAL') AS leaving_v"
                + s.from() + " AND " + s.away() + " GROUP BY 1");
        c.params(s.params());
        for (Row x : c.list(y -> y)) {
            String cur = x.getString("cur");
            put(away, cur, x.getBigDecimal("away_v"));
            put(transit, cur, x.getBigDecimal("transit_v"));
            put(party, cur, x.getBigDecimal("party_v"));
            put(leaving, cur, x.getBigDecimal("leaving_v"));
        }
        return new Totals(away, transit, party, leaving, r.longValue("overdue_n"),
                r.longValue("returns_n"),
                r.longValue("today_n"), r.longValue("exceptions_n"), r.longValue("month_n"));
    }

    /** What is away, by origin branch, rolled up through the tree (only the branches the person reaches are listed). */
    private List<BranchRow> byBranch(Scope s, UUID underBranch) {
        var q = cs.sql("SELECT m.from_branch_id AS b, count(*) AS n, sum(i.value) AS v" + s.from() + " AND " + s.away()
                + " GROUP BY m.from_branch_id");
        q.params(s.params());
        Map<UUID, Amount> own = new HashMap<>();
        q.list(r -> r).forEach(r -> own.put((UUID) r.get("b"), Amount.of(r, "n", "v")));
        var c = cs.sql("SELECT m.from_branch_id AS b, " + CURRENCY + " AS cur, sum(i.value) AS v" + s.from() + " AND " + s.away()
                + " GROUP BY 1, 2");
        c.params(s.params());
        for (Row r : c.list(x -> x)) {
            Amount a = own.get((UUID) r.get("b"));
            if (a != null) put(a, r.getString("cur"), r.getBigDecimal("v"));
        }

        BranchScope scope = access.scope();
        var bq = Branch.query(cs.getEm()).where(Branch._organisationId, CurrentUser.organisationId());
        if (!scope.all()) {
            List<UUID> reach = branches.reachableIds(scope);
            bq.andWhereIn(Branch._id, reach.isEmpty() ? List.of(new UUID(0, 0)) : reach);
        }
        List<Branch> tree = bq.list().stream()
                .filter(b -> s.branchPath() == null || inSubtree(b.getPath(), s.branchPath()))
                .sorted(Comparator.comparing(Branch::getPath)).toList();
        List<BranchRow> rows = new ArrayList<>();
        for (Branch b : tree) {
            long n = 0;
            BigDecimal v = BigDecimal.ZERO;
            Map<String, BigDecimal> cur = new TreeMap<>();
            for (Branch d : tree) {
                if (!inSubtree(d.getPath(), b.getPath())) continue;
                Amount a = own.get(d.getId());
                if (a == null) continue;
                n += a.assets();
                v = v.add(a.value());
                a.byCurrency().forEach((k, x) -> cur.merge(k, x, BigDecimal::add));
            }
            Amount mine = own.getOrDefault(b.getId(), Amount.none());
            rows.add(new BranchRow(b.getId(), b.getName(), b.getParentId(), b.getPath().split("\\.").length, mine, new Amount(n, v, cur)));
        }
        return rows;
    }

    private List<RouteRow> byRoute(Scope s, LocalDate day) {
        var q = cs.sql("SELECT m.from_branch_id AS f, m.to_branch_id AS t, count(DISTINCT m.id) AS movements, count(*) AS assets,"
                + " avg(:day - CAST(m.dispatched_at AS date)) AS days" + s.from() + " AND " + s.away()
                + " AND m.type = 'BRANCH_TO_BRANCH' GROUP BY m.from_branch_id, m.to_branch_id ORDER BY count(*) DESC");
        q.params(s.params());
        q.param("day", day);
        List<Row> rows = q.list(r -> r);
        Map<UUID, String> names = branchNames(rows.stream().flatMap(r -> java.util.stream.Stream.of((UUID) r.get("f"), (UUID) r.get("t"))).toList());
        return rows.stream().map(r -> new RouteRow((UUID) r.get("f"), names.get((UUID) r.get("f")), (UUID) r.get("t"),
                names.get((UUID) r.get("t")), r.longValue("movements"), r.longValue("assets"),
                Optional.ofNullable(r.getDouble("days")).orElse(0.0))).toList();
    }

    private List<AgeBand> byAge(Scope s, LocalDate day) {
        var q = cs.sql("SELECT DISTINCT m.id, CAST(m.dispatched_at AS date) AS out" + s.from() + " AND " + s.away());
        q.params(s.params());
        Map<String, Long> bands = new LinkedHashMap<>();
        for (String b : List.of("0-2", "3-7", "8-30", "31+")) bands.put(b, 0L);
        q.list(r -> r.getLocalDate("out")).forEach(out ->
                bands.merge(MovementRules.ageBand(Math.max(0, ChronoUnit.DAYS.between(out, day))), 1L, Long::sum));
        return bands.entrySet().stream().map(e -> new AgeBand(e.getKey(), e.getValue())).toList();
    }

    private List<MovementService.MovementSummaryView> topOverdue(Scope s, LocalDate day) {
        var q = cs.sql("SELECT m.id, min(" + s.expected() + ") AS due" + s.from() + " AND " + s.away()
                + " AND " + s.expected() + " < :day AND (i.reported_at IS NULL OR i.reported_at >= :end) GROUP BY m.id ORDER BY min(" + s.expected() + "), m.id LIMIT " + TOP);
        q.params(s.params());
        q.param("day", day);
        Map<UUID, LocalDate> due = new LinkedHashMap<>();
        q.list(r -> r).forEach(r -> due.put((UUID) r.get(0), r.getLocalDate("due")));
        if (due.isEmpty()) return List.of();
        Map<UUID, Movement> byId = new HashMap<>();
        Movement.query(cs.getEm()).whereIn(Movement._id, List.copyOf(due.keySet())).list().forEach(m -> byId.put(m.getId(), m));
        List<MovementService.MovementSummaryView> rows = movements.summaries(due.keySet().stream().map(byId::get).filter(Objects::nonNull).toList());
        // as at a past day, each row shows the date it was due then (overdue then), not today's
        return s.past() ? rows.stream().map(v -> v.dueAsAt(due.get(v.id()), day)).toList() : rows;
    }

    private List<ThirdPartyRow> topThirdParties(Scope s) {
        var q = cs.sql("SELECT m.third_party_id AS p, tp.name, count(*) AS n, sum(i.value) AS v" + s.from()
                .replaceFirst(" WHERE ", " JOIN third_party tp ON tp.organisation_id = m.organisation_id AND tp.id = m.third_party_id WHERE ")
                + " AND " + s.away() + " AND m.type = 'THIRD_PARTY' GROUP BY m.third_party_id, tp.name"
                + " ORDER BY sum(i.value) DESC NULLS LAST, count(*) DESC LIMIT " + TOP);
        q.params(s.params());
        List<ThirdPartyRow> rows = q.list(r -> new ThirdPartyRow((UUID) r.get("p"), r.getString("name"), r.longValue("n"),
                Objects.requireNonNullElse(r.getBigDecimal("v"), BigDecimal.ZERO), new TreeMap<>()));
        if (rows.isEmpty()) return rows;
        var c = cs.sql("SELECT m.third_party_id AS p, " + CURRENCY + " AS cur, sum(i.value) AS v" + s.from() + " AND " + s.away()
                + " AND m.type = 'THIRD_PARTY' AND m.third_party_id IN (:parties) GROUP BY 1, 2");
        c.params(s.params());
        c.paramIn("parties", rows.stream().map(ThirdPartyRow::thirdPartyId).toList());
        Map<UUID, ThirdPartyRow> byId = new HashMap<>();
        rows.forEach(t -> byId.put(t.thirdPartyId(), t));
        for (Row r : c.list(x -> x)) {
            ThirdPartyRow t = byId.get((UUID) r.get("p"));
            BigDecimal v = r.getBigDecimal("v");
            if (t != null && v != null) t.byCurrency().merge(r.getString("cur"), v, BigDecimal::add);
        }
        return rows;
    }

    /** Movements dispatched and completed per week (weeks from Monday), the last {@value #TREND_WEEKS} up to the day. */
    private List<WeekRow> trend(Scope s, LocalDate day) {
        LocalDate lastWeek = day.minusDays(day.getDayOfWeek().getValue() - 1L);
        LocalDate firstWeek = lastWeek.minusWeeks(TREND_WEEKS - 1L);
        OffsetDateTime from = firstWeek.atStartOfDay().atOffset(ZoneOffset.UTC);
        var q = cs.sql("SELECT DISTINCT m.id, m.dispatched_at, m.completed_at" + s.from()
                + " AND ((m.dispatched_at >= :from AND m.dispatched_at < :end) OR (m.completed_at >= :from AND m.completed_at < :end))");
        q.params(s.params());
        q.param("from", from);
        Map<LocalDate, long[]> weeks = new TreeMap<>();
        for (int w = 0; w < TREND_WEEKS; w++) weeks.put(firstWeek.plusWeeks(w), new long[2]);
        OffsetDateTime end = (OffsetDateTime) s.params().get("end");
        for (Row r : q.list(x -> x)) {
            OffsetDateTime out = r.getOffsetDateTime("dispatched_at");
            OffsetDateTime done = r.getOffsetDateTime("completed_at");
            if (out != null && !out.isBefore(from) && out.isBefore(end)) bump(weeks, out.toLocalDate(), 0);
            if (done != null && !done.isBefore(from) && done.isBefore(end)) bump(weeks, done.toLocalDate(), 1);
        }
        return weeks.entrySet().stream().map(e -> new WeekRow(e.getKey(), e.getValue()[0], e.getValue()[1])).toList();
    }

    /** An item's currency: its asset's, else its movement's. */
    static final String CURRENCY = "COALESCE((SELECT ca.currency FROM asset ca WHERE ca.organisation_id = i.organisation_id AND ca.id = i.asset_id),"
            + " m.currency)";

    private static void put(Amount a, String currency, BigDecimal value) {
        if (currency != null && value != null && value.signum() != 0) a.byCurrency().merge(currency, value, BigDecimal::add);
    }

    private static void bump(Map<LocalDate, long[]> weeks, LocalDate date, int index) {
        long[] w = weeks.get(date.minusDays(date.getDayOfWeek().getValue() - 1L));
        if (w != null) w[index]++;
    }

    // ---- scope

    /**
     * The items counted: of the organisation's movements within reach (origin or destination), of reachable sectors,
     * under the branch (origin or destination) when given; {@code end} is the moment counted (null: now).
     */
    record Scope(String from, Map<String, Object> params, String branchPath, boolean past) {
        /** Away at {@code :end}: dispatched, and not yet received, resolved or completed. */
        String away() {
            return "(i.dispatched_at < :end AND (i.received_at IS NULL OR i.received_at >= :end)"
                    + " AND (i.resolved_at IS NULL OR i.resolved_at >= :end) AND (m.completed_at IS NULL OR m.completed_at >= :end))";
        }

        /**
         * The movement's expected date as it stood at {@code :end}: the date an extension made after it started from,
         * else the date now. Counting now ({@code past} false), no extension can come after, so it is the date now.
         */
        String expected() {
            return past ? EXPECTED_AT_END : "m.expected_on";
        }
    }

    // the first later extension's 'from' (JSON null when the movement had no date then), else the date now; one lookup
    static final String EXPECTED_AT_END = "CAST(COALESCE((SELECT jsonb_build_object('d', xs.data -> 'from') FROM movement_step xs"
            + " WHERE xs.organisation_id = m.organisation_id AND xs.movement_id = m.id AND xs.step = 'EXTENDED' AND xs.occurred_at >= :end"
            + " ORDER BY xs.occurred_at, xs.id LIMIT 1), jsonb_build_object('d', to_jsonb(m.expected_on))) ->> 'd' AS date)";

    Scope scope(UUID branchId, String sector, OffsetDateTime end) {
        BranchScope branchScope = access.scope();
        SectorScope sectors = access.sectorScope();
        String branchPath = branchId == null ? null : branches.getReachable(branchId).getPath();
        // a sector chosen (the switcher) counts only its assets; 404 SECTOR_NOT_FOUND out of reach
        String code = movements.sector(sector);
        return scope(CurrentUser.organisationId(), branchScope.all() ? null : branches.reachableIds(branchScope),
                code != null ? List.of(code) : sectors.all() ? null : sectors.filter(sectors.codes()), branchPath,
                end == null ? com.pointregister.utils.AppTime.now() : end, end != null);
    }

    /** Pure: the FROM and WHERE of every overview query, with its parameters. */
    static Scope scope(UUID organisationId, List<UUID> reachableBranches, List<String> reachableSectors, String branchPath,
                       OffsetDateTime end) {
        return scope(organisationId, reachableBranches, reachableSectors, branchPath, end, true);
    }

    /** As above; {@code past}: {@code end} is a past day's end (an "as at" overview), not now. */
    static Scope scope(UUID organisationId, List<UUID> reachableBranches, List<String> reachableSectors, String branchPath,
                       OffsetDateTime end, boolean past) {
        StringBuilder sql = new StringBuilder(" FROM movement_item i JOIN movement m ON m.organisation_id = i.organisation_id"
                + " AND m.id = i.movement_id WHERE m.organisation_id = :org AND m.deleted_at IS NULL AND i.deleted_at IS NULL");
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("org", organisationId);
        p.put("end", end);
        if (reachableBranches != null) {
            sql.append(" AND (m.from_branch_id IN (:reach) OR m.to_branch_id IN (:reach))");
            p.put("reach", reachableBranches.isEmpty() ? List.of(new UUID(0, 0)) : reachableBranches);
        }
        if (reachableSectors != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM asset sa WHERE sa.organisation_id = i.organisation_id AND sa.id = i.asset_id"
                    + " AND sa.sector_code IN (:sectors))");
            p.put("sectors", reachableSectors.isEmpty() ? List.of("") : reachableSectors);
        }
        if (branchPath != null) {
            sql.append(" AND EXISTS (SELECT 1 FROM branch sb WHERE sb.organisation_id = m.organisation_id"
                    + " AND sb.id IN (m.from_branch_id, m.to_branch_id) AND sb.path <@ CAST(:branchPath AS ltree))");
            p.put("branchPath", branchPath);
        }
        return new Scope(sql.toString(), p, branchPath, past);
    }

    private Map<UUID, String> branchNames(Collection<UUID> ids) {
        Map<UUID, String> names = new HashMap<>();
        List<UUID> list = ids.stream().filter(Objects::nonNull).distinct().toList();
        if (!list.isEmpty()) Branch.query(cs.getEm()).whereIn(Branch._id, list).list().forEach(b -> names.put(b.getId(), b.getName()));
        return names;
    }

    static boolean inSubtree(String path, String root) {
        return path.equals(root) || path.startsWith(root + ".");
    }

    /** The end of the day (the start of the next), UTC like the rest of the app's dates. */
    static OffsetDateTime endOf(LocalDate day) {
        return day.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC);
    }
}
