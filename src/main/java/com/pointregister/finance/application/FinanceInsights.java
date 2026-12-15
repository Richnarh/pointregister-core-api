package com.pointregister.finance.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.access.application.SectorScope;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.finance.domain.AssetBook;
import com.pointregister.finance.domain.Book;
import com.pointregister.finance.domain.FinanceSettings;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.*;

/**
 * What the finance screens and reports read: the dashboard, an asset's depreciation schedule to the end of its life,
 * and the accounting book "as at" any date, rolled back from today's book values through the posted runs, the
 * depreciation charged on disposals and the value adjustments since (each adjustment keeps the book's values before
 * it). Everything follows the caller's reach and the branch and sector switchers.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class FinanceInsights {
    static final ZoneId ZONE = ZoneId.of("Africa/Accra");
    /** The longest projection: 100 years of months. */
    static final int MAX_MONTHS = 1200;

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final AssetLedger ledger;
    private final FinanceSettingsService settings;

    public FinanceInsights(CrudService cs, AccessService access, BranchService branches, AssetLedger ledger, FinanceSettingsService settings) {
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.ledger = ledger;
        this.settings = settings;
    }

    static LocalDate today() {
        return AppTime.now().atZoneSameInstant(ZONE).toLocalDate();
    }

    // ---- the scope: reach and the switchers, on assets aliased a

    /** A condition on {@code a} (the asset) with its parameters. */
    record Scope(String where, Map<String, Object> params) {
    }

    Scope scope(UUID branchId, String sectorIn) {
        List<String> w = new ArrayList<>();
        Map<String, Object> p = new HashMap<>();
        BranchScope reach = access.scope();
        if (!reach.all()) {
            List<UUID> ids = branches.reachableIds(reach);
            p.put("reach", ids.isEmpty() ? List.of(new UUID(0, 0)) : ids);
            w.add("a.branch_id IN (:reach)");
        }
        if (branchId != null) {
            p.put("branchPath", branches.getReachable(branchId).getPath());
            p.put("scopeOrg", CurrentUser.organisationId());
            w.add("a.branch_id IN (SELECT x.id FROM branch x WHERE x.organisation_id = :scopeOrg AND x.path <@ CAST(:branchPath AS ltree))");
        }
        String sector = sectorIn == null || sectorIn.isBlank() ? null : sectorIn.strip().toUpperCase(Locale.ROOT);
        SectorScope sectors = access.sectorScope();
        if (sector != null) {
            access.requireSector(sector);
            p.put("sector", sector);
            w.add("a.sector_code = :sector");
        } else if (!sectors.all()) {
            List<String> codes = sectors.filter(sectors.codes());
            p.put("sectors", codes.isEmpty() ? List.of("") : codes);
            w.add("a.sector_code IN (:sectors)");
        }
        return new Scope(w.isEmpty() ? "true" : String.join(" AND ", w), p);
    }

    // ---- the dashboard

    public record BookTotals(Book.Type book, long assets, BigDecimal cost, BigDecimal accumulated, BigDecimal nbv) {
    }

    public record RunStatus(UUID id, String number, int year, int month, String status) {
    }

    public record Dashboard(List<BookTotals> books, RunStatus thisMonthRun, RunStatus lastPostedRun, long disposalsPendingApproval,
                            long disposalsApproved, long nonCapitalised, long missingFinanceData, BigDecimal depreciationThisYear,
                            String currency) {
    }

    /** {@code GET /finance/dashboard?branchId=&sector=}. */
    public Dashboard dashboard(UUID branchId, String sector) {
        Scope s = scope(branchId, sector);
        UUID org = CurrentUser.organisationId();
        List<BookTotals> totals = cs.sql("""
                        SELECT bk.type, count(*) AS n, COALESCE(sum(ab.cost), 0) AS cost,
                               COALESCE(sum(ab.accumulated + ab.impairment), 0) AS acc, COALESCE(sum(ab.nbv), 0) AS nbv
                        FROM asset_book ab JOIN book bk ON bk.id = ab.book_id JOIN asset a ON a.id = ab.asset_id
                        WHERE ab.deleted_at IS NULL AND ab.capitalised AND ab.status <> 'DISPOSED' AND a.deleted_at IS NULL AND\s""" + s.where()
                        + " GROUP BY bk.type ORDER BY bk.type").params(s.params())
                .list(r -> new BookTotals(Book.Type.valueOf(r.getString(0)), ((Number) r.get(1)).longValue(), (BigDecimal) r.get(2),
                        (BigDecimal) r.get(3), (BigDecimal) r.get(4)));
        YearMonth now = YearMonth.from(today());
        RunStatus thisMonth = cs.sql("""
                        SELECT r.id, r.number, r.year, r.month, r.status FROM depreciation_run r JOIN book bk ON bk.id = r.book_id
                        WHERE bk.type = 'ACCOUNTING' AND r.deleted_at IS NULL AND r.year = :y AND r.month = :m ORDER BY r.created_at DESC LIMIT 1""")
                .param("y", now.getYear()).param("m", now.getMonthValue()).list(FinanceInsights::run).stream().findFirst().orElse(null);
        RunStatus lastPosted = cs.sql("""
                        SELECT r.id, r.number, r.year, r.month, r.status FROM depreciation_run r JOIN book bk ON bk.id = r.book_id
                        WHERE bk.type = 'ACCOUNTING' AND r.deleted_at IS NULL AND r.status = 'POSTED' ORDER BY r.year DESC, r.month DESC LIMIT 1""")
                .list(FinanceInsights::run).stream().findFirst().orElse(null);
        // disposals whose assets are all in scope
        String lotInScope = " AND NOT EXISTS (SELECT 1 FROM disposal_item i JOIN asset a ON a.id = i.asset_id WHERE i.disposal_id = d.id"
                + " AND i.deleted_at IS NULL AND NOT (" + s.where() + "))";
        long pending = count("SELECT count(*) FROM disposal d WHERE d.deleted_at IS NULL AND d.status = 'PENDING_APPROVAL'" + lotInScope, s);
        long approved = count("SELECT count(*) FROM disposal d WHERE d.deleted_at IS NULL AND d.status = 'APPROVED'" + lotInScope, s);
        long nonCap = count("""
                SELECT count(*) FROM asset_book ab JOIN book bk ON bk.id = ab.book_id AND bk.type = 'ACCOUNTING' JOIN asset a ON a.id = ab.asset_id
                WHERE ab.deleted_at IS NULL AND NOT ab.capitalised AND ab.status <> 'DISPOSED' AND a.deleted_at IS NULL
                  AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND\s""" + s.where(), s);
        // no book yet, or a book that cannot depreciate (no date, life or rate)
        long missing = count("""
                SELECT count(*) FROM asset a WHERE a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND (NOT EXISTS (
                  SELECT 1 FROM asset_book ab JOIN book bk ON bk.id = ab.book_id AND bk.type = 'ACCOUNTING' WHERE ab.asset_id = a.id AND ab.deleted_at IS NULL)
                  OR EXISTS (SELECT 1 FROM asset_book ab JOIN book bk ON bk.id = ab.book_id AND bk.type = 'ACCOUNTING'
                             WHERE ab.asset_id = a.id AND ab.deleted_at IS NULL AND ab.status = 'INCOMPLETE')) AND\s""" + s.where(), s);
        FinanceSettings fs = settings.current(org);
        LocalDate fyStart = yearStart(today(), fs.getFyStartMonth());
        Map<String, Object> p = new HashMap<>(s.params());
        p.put("fromKey", fyStart.getYear() * 12 + fyStart.getMonthValue());
        BigDecimal thisYear = cs.sql("""
                        SELECT COALESCE(sum(l.amount), 0) FROM depreciation_line l JOIN depreciation_run r ON r.id = l.run_id
                        JOIN book bk ON bk.id = r.book_id AND bk.type = 'ACCOUNTING' JOIN asset a ON a.id = l.asset_id
                        WHERE r.status = 'POSTED' AND r.deleted_at IS NULL AND l.deleted_at IS NULL AND r.year * 12 + r.month >= :fromKey AND\s"""
                        + s.where()).params(p).scalar(BigDecimal.class);
        return new Dashboard(totals, thisMonth, lastPosted, pending, approved, nonCap, missing, thisYear == null ? BigDecimal.ZERO : thisYear,
                fs.getCurrency());
    }

    private long count(String sql, Scope s) {
        Long n = cs.sql(sql).params(s.params()).scalar(Long.class);
        return n == null ? 0 : n;
    }

    private static RunStatus run(com.pointregister.factory.Row r) {
        return new RunStatus((UUID) r.get(0), r.getString(1), ((Number) r.get(2)).intValue(), ((Number) r.get(3)).intValue(), r.getString(4));
    }

    /** The first day of the financial year holding {@code d}, the year starting in {@code startMonth}. */
    static LocalDate yearStart(LocalDate d, int startMonth) {
        LocalDate s = LocalDate.of(d.getYear(), startMonth, 1);
        return s.isAfter(d) ? s.minusYears(1) : s;
    }

    // ---- an asset's schedule to the end of its life

    public record ScheduleLine(YearMonth month, BigDecimal charge, BigDecimal accumulated, BigDecimal nbv) {
    }

    public record ScheduleYear(int year, BigDecimal charge, BigDecimal nbvAtEnd) {
    }

    public record Schedule(UUID assetId, AssetBook.Method method, String status, BigDecimal cost, BigDecimal residual, BigDecimal accumulated,
                           BigDecimal nbv, YearMonth depreciatedTo, YearMonth endsIn, String note, List<ScheduleYear> years,
                           List<ScheduleLine> months) {
    }

    /**
     * {@code GET /assets/{id}/books/schedule}: the accounting book's charge month by month from the next month not
     * charged to the end of the asset's life (the residual value reached), by the method and convention; and by
     * calendar year. Units of production cannot be foreseen (no meter readings yet): the note says so. 404
     * {@code ASSET_NOT_FOUND}.
     */
    public Schedule schedule(UUID assetId) {
        AssetLedger.AssetRef a = ledger.reachable(assetId);
        UUID org = CurrentUser.organisationId();
        Book acc = Book.query(cs.getEm()).where(Book._type, Book.Type.ACCOUNTING).andWhereIsNull(Book._deletedAt).execute();
        AssetBook ab = acc == null ? null : AssetBook.query(cs.getEm()).where(AssetBook._assetId, a.id()).andWhere(AssetBook._bookId, acc.getId())
                .andWhereIsNull(AssetBook._deletedAt).execute();
        if (ab == null) {
            return new Schedule(a.id(), null, null, null, null, null, null, null, null, "The asset has no accounting book yet: open its Finance tab.",
                    List.of(), List.of());
        }
        YearMonth depTo = ab.getDepreciatedTo() == null ? null : YearMonth.from(ab.getDepreciatedTo());
        String note = null;
        List<ScheduleLine> months = List.of();
        if (!ab.isCapitalised()) note = "Below the capitalisation threshold: not depreciated.";
        else if (ab.getStatus() == AssetBook.Status.DISPOSED) note = "Disposed of on " + ab.getDisposedOn() + ".";
        else if (ab.getStatus() == AssetBook.Status.INCOMPLETE) note = "The book is missing its date in service, life or rate.";
        else if (ab.getMethod() == AssetBook.Method.NONE) note = "Not depreciated (land, artwork, assets under construction).";
        else if (ab.getMethod() == AssetBook.Method.UNITS_OF_PRODUCTION) note = "Units of production: the charge follows the meter readings.";
        else if (ab.getStatus() == AssetBook.Status.FULLY_DEPRECIATED) note = "Fully depreciated.";
        else months = project(DepreciationRunService.state(ab), ab.getAccumulated().add(ab.getImpairment()), ab.getResidual(),
                    settings.current(org).getConvention(), settings.current(org).getFyStartMonth());
        Map<Integer, BigDecimal> byYear = new TreeMap<>();
        Map<Integer, BigDecimal> nbvEnd = new TreeMap<>();
        for (ScheduleLine l : months) {
            byYear.merge(l.month().getYear(), l.charge(), BigDecimal::add);
            nbvEnd.put(l.month().getYear(), l.nbv());
        }
        List<ScheduleYear> years = byYear.entrySet().stream().map(e -> new ScheduleYear(e.getKey(), e.getValue(), nbvEnd.get(e.getKey()))).toList();
        return new Schedule(a.id(), ab.getMethod(), ab.getStatus().name(), ab.getCost(), ab.getResidual(), ab.getAccumulated().add(ab.getImpairment()),
                ab.getNbv(), depTo, months.isEmpty() ? null : months.getLast().month(), note, years, months);
    }

    /**
     * Pure: the months charged from the state on, one at a time, until the residual value is reached (or
     * {@link #MAX_MONTHS}). Each line: the month, its charge, the accumulated depreciation and the value after it.
     */
    static List<ScheduleLine> project(DepreciationRules.State start, BigDecimal accumulated, BigDecimal residual, FinanceSettings.Convention convention) {
        return project(start, accumulated, residual, convention, 1);
    }

    /** As above, for a financial year starting in {@code fyStartMonth}. */
    static List<ScheduleLine> project(DepreciationRules.State start, BigDecimal accumulated, BigDecimal residual, FinanceSettings.Convention convention,
                                      int fyStartMonth) {
        List<ScheduleLine> out = new ArrayList<>();
        DepreciationRules.State s = start;
        BigDecimal acc = accumulated;
        YearMonth month = s.depreciatedTo() == null ? (s.inService() == null ? null : DepreciationRules.firstMonth(s.inService(), convention, fyStartMonth))
                : s.depreciatedTo().plusMonths(1);
        if (month == null) return out;
        for (int i = 0; i < MAX_MONTHS; i++, month = month.plusMonths(1)) {
            DepreciationRules.Charge ch = DepreciationRules.chargeTo(s, month, convention, null, null, fyStartMonth);
            if (ch.none()) {
                if (s.nbv().compareTo(residual == null ? BigDecimal.ZERO : residual) <= 0) break;
                continue;
            }
            acc = acc.add(ch.amount());
            out.add(new ScheduleLine(month, ch.amount(), acc, ch.nbvAfter()));
            s = new DepreciationRules.State(s.method(), s.cost(), s.residual(), s.lifeMonths(), s.annualRate(), s.totalUnits(), ch.unitsUsedAfter(),
                    ch.nbvAfter(), ch.monthsChargedAfter(), s.inService(), ch.chargedTo());
            if (ch.finalCharge() || ch.amount().signum() == 0) break;
        }
        return out;
    }

    // ---- the accounting book as at a date

    /** One asset's accounting book on a date: cost, accumulated depreciation and impairment, net book value. */
    public record AsAt(UUID assetBookId, UUID assetId, String code, String name, UUID categoryId, String category, UUID branchId, String branch,
                       LocalDate inService, BigDecimal cost, BigDecimal accumulated, BigDecimal nbv) {
    }

    /**
     * The capitalised assets in service on {@code date} and not yet disposed of, with their accounting book as it stood
     * at the end of that day: today's values (or those frozen at the disposal) less what happened after. A value
     * adjustment after the date restores the values it found (less runs posted after the date but before it); without
     * one, the runs whose month ends after the date and the depreciation charged on a disposal after it are taken back.
     */
    List<AsAt> asAt(LocalDate date, Scope s) {
        Map<String, Object> p = new HashMap<>(s.params());
        p.put("d", date);
        List<AsAt> base = cs.sql("""
                        SELECT ab.id AS book_row, ab.asset_id, a.code, a.name AS asset_name, a.category_id, c.name AS category_name, a.branch_id,
                               b.name AS branch_name, ab.in_service_date, ab.cost, ab.accumulated + ab.impairment AS acc, ab.nbv
                        FROM asset_book ab JOIN book bk ON bk.id = ab.book_id AND bk.type = 'ACCOUNTING' JOIN asset a ON a.id = ab.asset_id
                        JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id
                        WHERE ab.deleted_at IS NULL AND ab.capitalised AND ab.in_service_date <= :d
                          AND (ab.disposed_on IS NULL OR ab.disposed_on > :d) AND\s""" + s.where() + " ORDER BY c.name, a.code, a.name")
                .params(p).list(r -> new AsAt((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(3), (UUID) r.get(4), r.getString(5),
                        (UUID) r.get(6), r.getString(7), localDate(r.get(8)), (BigDecimal) r.get(9), (BigDecimal) r.get(10), (BigDecimal) r.get(11)));
        if (base.isEmpty()) return base;
        List<UUID> rows = base.stream().map(AsAt::assetBookId).toList();
        // the first adjustment after the date, per book row: the values it found, and when it was made
        record Found(BigDecimal cost, BigDecimal acc, BigDecimal nbv, java.time.OffsetDateTime at) {
        }
        Map<UUID, Found> firstAfter = new HashMap<>();
        for (List<UUID> chunk : chunks(rows)) {
            cs.sql("""
                            SELECT DISTINCT ON (v.asset_book_id) v.asset_book_id, CAST(v.old_values AS text) AS old_values, v.created_at
                            FROM value_adjustment v WHERE v.asset_book_id IN (:rows) AND v.deleted_at IS NULL AND v.effective_date > :d
                            ORDER BY v.asset_book_id, v.effective_date, v.created_at""")
                    .param("rows", chunk).param("d", date)
                    .list(r -> {
                        JsonNode old = JournalWriter.JSON.readTree(r.getString(1));
                        BigDecimal cost = dec(old, "cost");
                        BigDecimal acc = dec(old, "accumulated").add(dec(old, "impairment"));
                        BigDecimal nbv = old.has("nbv") ? dec(old, "nbv") : cost.subtract(acc);
                        firstAfter.put((UUID) r.get(0), new Found(cost, acc, nbv, offset(r.get(2))));
                        return null;
                    });
        }
        // runs whose month ends after the date: their charge per book row (and when posted)
        record Charge(UUID row, BigDecimal amount, java.time.OffsetDateTime postedAt) {
        }
        Map<UUID, List<Charge>> later = new HashMap<>();
        int key = date.getYear() * 12 + date.getMonthValue();
        boolean monthEnd = date.equals(YearMonth.from(date).atEndOfMonth());
        for (List<UUID> chunk : chunks(rows)) {
            cs.sql("""
                            SELECT l.asset_book_id, l.amount, r.posted_at FROM depreciation_line l JOIN depreciation_run r ON r.id = l.run_id
                            WHERE l.asset_book_id IN (:rows) AND l.deleted_at IS NULL AND r.deleted_at IS NULL AND r.status = 'POSTED'
                              AND (r.year * 12 + r.month > :key OR (r.year * 12 + r.month = :key AND NOT :monthEnd))""")
                    .param("rows", chunk).param("key", key).param("monthEnd", monthEnd)
                    .list(r -> later.computeIfAbsent((UUID) r.get(0), k -> new ArrayList<>())
                            .add(new Charge((UUID) r.get(0), (BigDecimal) r.get(1), offset(r.get(2)))));
        }
        // depreciation charged on a disposal after the date (the asset still held on it)
        Map<UUID, BigDecimal> disposalCharge = new HashMap<>();
        List<UUID> assetIds = base.stream().map(AsAt::assetId).toList();
        for (List<UUID> chunk : chunks(assetIds)) {
            cs.sql("""
                            SELECT j.asset_id, sum(j.credit) AS charged FROM journal_line j
                            WHERE j.asset_id IN (:ids) AND j.source_type = 'DISPOSAL_DEPRECIATION' AND j.account_role = 'ACCUMULATED_DEPRECIATION'
                              AND j.deleted_at IS NULL AND j.line_date > :d GROUP BY j.asset_id""")
                    .param("ids", chunk).param("d", date)
                    .list(r -> disposalCharge.put((UUID) r.get(0), (BigDecimal) r.get(1)));
        }
        List<AsAt> out = new ArrayList<>(base.size());
        for (AsAt b : base) {
            Found f = firstAfter.get(b.assetBookId());
            BigDecimal cost;
            BigDecimal acc;
            BigDecimal nbv;
            BigDecimal back = BigDecimal.ZERO;
            if (f != null) {
                cost = f.cost();
                acc = f.acc();
                nbv = f.nbv();
                for (Charge c : later.getOrDefault(b.assetBookId(), List.of())) {
                    if (c.postedAt() != null && f.at() != null && c.postedAt().isBefore(f.at())) back = back.add(c.amount());
                }
            } else {
                cost = b.cost();
                acc = b.accumulated();
                nbv = b.nbv();
                for (Charge c : later.getOrDefault(b.assetBookId(), List.of())) back = back.add(c.amount());
                back = back.add(disposalCharge.getOrDefault(b.assetId(), BigDecimal.ZERO));
            }
            out.add(new AsAt(b.assetBookId(), b.assetId(), b.code(), b.name(), b.categoryId(), b.category(), b.branchId(), b.branch(), b.inService(),
                    cost, acc.subtract(back), nbv.add(back)));
        }
        return out;
    }

    private static List<List<UUID>> chunks(List<UUID> ids) {
        List<List<UUID>> out = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += 1000) out.add(ids.subList(i, Math.min(ids.size(), i + 1000)));
        return out;
    }

    private static BigDecimal dec(JsonNode n, String field) {
        JsonNode v = n.get(field);
        return v == null || v.isNull() ? BigDecimal.ZERO : v.decimalValue();
    }

    static LocalDate localDate(Object v) {
        if (v == null) return null;
        if (v instanceof LocalDate d) return d;
        if (v instanceof java.sql.Date d) return d.toLocalDate();
        return LocalDate.parse(v.toString());
    }

    static java.time.OffsetDateTime offset(Object v) {
        if (v == null) return null;
        if (v instanceof java.time.OffsetDateTime o) return o;
        if (v instanceof java.time.Instant i) return i.atOffset(java.time.ZoneOffset.UTC);
        if (v instanceof java.sql.Timestamp t) return t.toInstant().atOffset(java.time.ZoneOffset.UTC);
        return java.time.OffsetDateTime.parse(v.toString());
    }
}
