package com.pointregister.finance.application;

import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.finance.domain.AssetBook;
import com.pointregister.finance.domain.Book;
import com.pointregister.finance.domain.FinanceSettings;
import com.pointregister.organisation.application.OrganisationService;
import com.pointregister.report.application.ReportDocument;
import com.pointregister.report.application.ReportDocument.Fact;
import com.pointregister.report.application.ReportDocument.TableBuilder;
import com.pointregister.report.application.ReportLayouts;
import com.pointregister.report.application.ReportWriter;
import com.pointregister.utils.CurrentUser;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Function;

/**
 * The finance reports (Phase 7), PDF or Excel, within the caller's reach and the switchers:
 * <ul>
 *   <li>schedule: the fixed asset schedule, opening + additions − depreciation ± revaluation and impairment − disposals
 *       = closing, by category and branch (the tax book: the pools);</li>
 *   <li>depreciation: the posted charge per asset per run; forecast: each asset's charge per year to the end of its life;</li>
 *   <li>nbv-register: the accounting book as at any date;</li>
 *   <li>additions-disposals: the period's additions, and its disposals with their gain or loss;</li>
 *   <li>capital-allowance: the GRA pools of the year of assessment;</li>
 *   <li>revaluations: revaluations, impairments and their reversals;</li>
 *   <li>non-capitalised: assets below the threshold;</li>
 *   <li>reconciliation: the register against the books, and the books' movements against the journal.</li>
 * </ul>
 * The period defaults to the financial year so far.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class FinanceReports {
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMM yyyy", Locale.ENGLISH);
    private static final int MAX_ROWS = 10000;

    public enum Type { SCHEDULE, DEPRECIATION, FORECAST, NBV_REGISTER, ADDITIONS_DISPOSALS, CAPITAL_ALLOWANCE, REVALUATIONS, NON_CAPITALISED,
        RECONCILIATION }

    public record File(String fileName, String contentType, byte[] bytes) {
    }

    private final CrudService cs;
    private final FinanceInsights insights;
    private final FinanceSettingsService settings;
    private final OrganisationService organisations;

    public FinanceReports(CrudService cs, FinanceInsights insights, FinanceSettingsService settings, OrganisationService organisations) {
        this.cs = cs;
        this.insights = insights;
        this.settings = settings;
        this.organisations = organisations;
    }

    /** The period of a report: its first and last day. */
    record Period(LocalDate from, LocalDate to) {
    }

    /**
     * {@code GET /reports/finance/{type}?format=&bookId=&from=&to=&branchId=&sector=}. 400 {@code FORMAT_INVALID},
     * {@code PERIOD_INVALID}; 404 {@code REPORT_NOT_FOUND}, {@code BOOK_NOT_FOUND}.
     */
    public File report(String typeName, String format, UUID bookId, LocalDate from, LocalDate to, UUID branchId, String sector) {
        Type type = type(typeName);
        ReportWriter.Format f = ReportWriter.Format.of(format);
        if (f == null) throw new ApiError(HttpStatus.BAD_REQUEST, "The format is pdf or xlsx.", "FORMAT_INVALID");
        FinanceSettings fs = settings.current(CurrentUser.organisationId());
        LocalDate today = FinanceInsights.today();
        Period period = period(from, to, today, fs.getFyStartMonth());
        Book.Type book = book(bookId);
        FinanceInsights.Scope s = insights.scope(branchId, sector);
        ReportDocument d = switch (type) {
            case SCHEDULE -> book == Book.Type.TAX ? capitalAllowance(period, "Fixed asset schedule: tax book") : schedule(s, period, fs.getCurrency());
            case DEPRECIATION -> depreciation(s, period);
            case FORECAST -> forecast(s, fs);
            case NBV_REGISTER -> nbvRegister(s, period.to());
            case ADDITIONS_DISPOSALS -> additionsDisposals(s, period);
            case CAPITAL_ALLOWANCE -> capitalAllowance(period, "Capital allowance computation");
            case REVALUATIONS -> revaluations(s, period);
            case NON_CAPITALISED -> nonCapitalised(s);
            case RECONCILIATION -> reconciliation(s, period);
        };
        String name = "finance-" + type.name().toLowerCase(Locale.ROOT).replace('_', '-') + "-" + today + "." + f.extension;
        return new File(name, f.contentType, ReportWriter.write(d, f));
    }

    static Type type(String s) {
        try {
            return Type.valueOf(s.strip().toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (RuntimeException e) {
            throw new ApiError(HttpStatus.NOT_FOUND, "There is no finance report called " + s + ".", "REPORT_NOT_FOUND");
        }
    }

    /** From the start of the financial year to today by default; at most 10 years, from before to (400 {@code PERIOD_INVALID}). */
    static Period period(LocalDate from, LocalDate to, LocalDate today, int fyStartMonth) {
        LocalDate end = to != null ? to : today;
        LocalDate start = from != null ? from : FinanceInsights.yearStart(end, fyStartMonth);
        if (start.isAfter(end) || start.isBefore(end.minusYears(10))) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Choose a period of at most 10 years, from before to.", "PERIOD_INVALID");
        }
        return new Period(start, end);
    }

    private Book.Type book(UUID bookId) {
        if (bookId == null) return Book.Type.ACCOUNTING;
        Book b = Book.query(cs.getEm()).where(Book._id, bookId).andWhereIsNull(Book._deletedAt).execute();
        if (b == null) throw new ApiError(HttpStatus.NOT_FOUND, "Book not found", "BOOK_NOT_FOUND");
        return b.getType();
    }

    // ---- the fixed asset schedule

    /** One asset's movement in the period. */
    static final class Move {
        BigDecimal opening = BigDecimal.ZERO;
        BigDecimal additions = BigDecimal.ZERO;
        BigDecimal depreciation = BigDecimal.ZERO;
        BigDecimal revaluation = BigDecimal.ZERO;
        BigDecimal impairment = BigDecimal.ZERO;
        BigDecimal disposals = BigDecimal.ZERO;
        BigDecimal closing = BigDecimal.ZERO;
        BigDecimal openingCost = BigDecimal.ZERO;
        BigDecimal openingAcc = BigDecimal.ZERO;
        BigDecimal closingCost = BigDecimal.ZERO;
        BigDecimal closingAcc = BigDecimal.ZERO;

        void add(Move m) {
            opening = opening.add(m.opening);
            additions = additions.add(m.additions);
            depreciation = depreciation.add(m.depreciation);
            revaluation = revaluation.add(m.revaluation);
            impairment = impairment.add(m.impairment);
            disposals = disposals.add(m.disposals);
            closing = closing.add(m.closing);
            openingCost = openingCost.add(m.openingCost);
            openingAcc = openingAcc.add(m.openingAcc);
            closingCost = closingCost.add(m.closingCost);
            closingAcc = closingAcc.add(m.closingAcc);
        }

        /** What the movements do not explain (0 when the books tie). */
        BigDecimal difference() {
            return closing.subtract(opening.add(additions).subtract(depreciation).add(revaluation).subtract(impairment).subtract(disposals));
        }
    }

    /** An asset's labels for grouping. */
    record Who(String category, String branch) {
    }

    Map<UUID, Move> movements(FinanceInsights.Scope s, Period period, Map<UUID, Who> who) {
        Map<UUID, Move> out = new HashMap<>();
        Function<UUID, Move> m = id -> out.computeIfAbsent(id, k -> new Move());
        for (FinanceInsights.AsAt a : insights.asAt(period.from().minusDays(1), s)) {
            Move x = m.apply(a.assetId());
            x.opening = a.nbv();
            x.openingCost = a.cost();
            x.openingAcc = a.accumulated();
            who.put(a.assetId(), new Who(a.category(), a.branch()));
        }
        for (FinanceInsights.AsAt a : insights.asAt(period.to(), s)) {
            Move x = m.apply(a.assetId());
            x.closing = a.nbv();
            x.closingCost = a.cost();
            x.closingAcc = a.accumulated();
            who.put(a.assetId(), new Who(a.category(), a.branch()));
        }
        Map<String, Object> p = params(s, period);
        String base = " FROM asset_book ab JOIN book bk ON bk.id = ab.book_id AND bk.type = 'ACCOUNTING' JOIN asset a ON a.id = ab.asset_id"
                + " JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id";
        // new in service in the period: the cost they came in at (before any later adjustment)
        cs.sql("SELECT ab.asset_id, COALESCE((SELECT CAST(v.old_values ->> 'cost' AS numeric) FROM value_adjustment v WHERE v.asset_book_id = ab.id"
                        + " AND v.deleted_at IS NULL AND v.type <> 'OPENING_BALANCE' ORDER BY v.effective_date, v.created_at LIMIT 1), ab.cost) AS came_in,"
                        + " c.name AS category_name, b.name AS branch_name" + base
                        + " WHERE ab.deleted_at IS NULL AND ab.capitalised AND ab.in_service_date BETWEEN :from AND :to AND " + s.where())
                .params(p).list(r -> {
                    m.apply((UUID) r.get(0)).additions = (BigDecimal) r.get(1);
                    who.putIfAbsent((UUID) r.get(0), new Who(r.getString(2), r.getString(3)));
                    return null;
                });
        // value adjustments of the period: additions, revaluations, impairments (the book's value before and after)
        cs.sql("SELECT ab.asset_id, v.type, v.amount, CAST(v.old_values AS text) AS old_values, CAST(v.new_values AS text) AS new_values,"
                        + " c.name AS category_name, b.name AS branch_name FROM value_adjustment v JOIN asset_book ab ON ab.id = v.asset_book_id"
                        + " JOIN book bk ON bk.id = ab.book_id AND bk.type = 'ACCOUNTING' JOIN asset a ON a.id = ab.asset_id"
                        + " JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id"
                        + " WHERE v.deleted_at IS NULL AND v.effective_date BETWEEN :from AND :to"
                        + " AND v.type IN ('ADDITION', 'REVALUATION', 'IMPAIRMENT', 'IMPAIRMENT_REVERSAL') AND " + s.where())
                .params(p).list(r -> {
                    Move x = m.apply((UUID) r.get(0));
                    who.putIfAbsent((UUID) r.get(0), new Who(r.getString(5), r.getString(6)));
                    BigDecimal change = nbv(r.getString(4)).subtract(nbv(r.getString(3)));
                    switch (r.getString(1)) {
                        case "ADDITION" -> x.additions = x.additions.add(change);
                        case "REVALUATION" -> x.revaluation = x.revaluation.add(change);
                        default -> x.impairment = x.impairment.subtract(change);
                    }
                    return null;
                });
        // the posted charge of the runs whose month ends in the period, and the charge made on disposals in it
        p.put("fromKey", key(period.from().minusDays(1)));
        p.put("toKey", key(period.to()));
        p.put("fromEnd", period.from().minusDays(1).equals(YearMonth.from(period.from().minusDays(1)).atEndOfMonth()));
        p.put("toEnd", period.to().equals(YearMonth.from(period.to()).atEndOfMonth()));
        cs.sql("SELECT l.asset_id, sum(l.amount) AS charged FROM depreciation_line l JOIN depreciation_run r ON r.id = l.run_id"
                        + " JOIN book bk ON bk.id = r.book_id AND bk.type = 'ACCOUNTING' JOIN asset a ON a.id = l.asset_id"
                        + " WHERE r.status = 'POSTED' AND r.deleted_at IS NULL AND l.deleted_at IS NULL"
                        + " AND (r.year * 12 + r.month > :fromKey OR (r.year * 12 + r.month = :fromKey AND NOT :fromEnd))"
                        + " AND (r.year * 12 + r.month < :toKey OR (r.year * 12 + r.month = :toKey AND :toEnd)) AND " + s.where()
                        + " GROUP BY l.asset_id")
                .params(p).list(r -> m.apply((UUID) r.get(0)).depreciation = (BigDecimal) r.get(1));
        cs.sql("SELECT j.asset_id, sum(j.credit) AS charged FROM journal_line j JOIN asset a ON a.id = j.asset_id"
                        + " WHERE j.source_type = 'DISPOSAL_DEPRECIATION' AND j.account_role = 'ACCUMULATED_DEPRECIATION' AND j.deleted_at IS NULL"
                        + " AND j.line_date BETWEEN :from AND :to AND " + s.where() + " GROUP BY j.asset_id")
                .params(p).list(r -> {
                    Move x = m.apply((UUID) r.get(0));
                    x.depreciation = x.depreciation.add((BigDecimal) r.get(1));
                    return null;
                });
        // disposed of in the period: the value that left
        cs.sql("SELECT ab.asset_id, ab.nbv, c.name AS category_name, b.name AS branch_name" + base
                        + " WHERE ab.deleted_at IS NULL AND ab.capitalised AND ab.status = 'DISPOSED' AND ab.disposed_on BETWEEN :from AND :to AND "
                        + s.where())
                .params(p).list(r -> {
                    m.apply((UUID) r.get(0)).disposals = (BigDecimal) r.get(1);
                    who.putIfAbsent((UUID) r.get(0), new Who(r.getString(2), r.getString(3)));
                    return null;
                });
        return out;
    }

    private ReportDocument schedule(FinanceInsights.Scope s, Period period, String currency) {
        Map<UUID, Who> who = new HashMap<>();
        Map<UUID, Move> moves = movements(s, period, who);
        List<ReportDocument.Table> tables = new ArrayList<>();
        tables.add(scheduleTable("By category", moves, id -> who.get(id) == null ? "" : who.get(id).category()));
        tables.add(scheduleTable("By branch", moves, id -> who.get(id) == null ? "" : who.get(id).branch()));
        TableBuilder cost = new TableBuilder("Cost and accumulated depreciation by category", ReportLayouts.FIN_COST_SCHEDULE);
        for (Map.Entry<String, Move> e : grouped(moves, id -> who.get(id) == null ? "" : who.get(id).category()).entrySet()) {
            Move g = e.getValue();
            cost.row(e.getKey(), g.openingCost, g.openingAcc, g.closingCost, g.closingAcc, g.closing);
        }
        tables.add(cost.build());
        Move total = new Move();
        moves.values().forEach(total::add);
        List<Fact> facts = List.of(periodFact(period), new Fact("Book", "Accounting"), new Fact("Currency", currency),
                new Fact("Opening net book value", money(total.opening)), new Fact("Closing net book value", money(total.closing)),
                new Fact("Ties", total.difference().signum() == 0 ? "Yes" : "No: " + money(total.difference()) + " unexplained"));
        return new ReportDocument("Fixed asset schedule", orgName(), facts, tables);
    }

    private static ReportDocument.Table scheduleTable(String name, Map<UUID, Move> moves, Function<UUID, String> group) {
        TableBuilder t = new TableBuilder(name, ReportLayouts.FIN_SCHEDULE);
        Move total = new Move();
        for (Map.Entry<String, Move> e : grouped(moves, group).entrySet()) {
            Move g = e.getValue();
            t.row(e.getKey(), g.opening, g.additions, g.depreciation, g.revaluation, g.impairment, g.disposals, g.closing, g.difference());
            total.add(g);
        }
        t.row("Total", total.opening, total.additions, total.depreciation, total.revaluation, total.impairment, total.disposals, total.closing,
                total.difference());
        return t.build();
    }

    static Map<String, Move> grouped(Map<UUID, Move> moves, Function<UUID, String> group) {
        Map<String, Move> out = new TreeMap<>();
        moves.forEach((id, m) -> out.computeIfAbsent(group.apply(id) == null ? "" : group.apply(id), k -> new Move()).add(m));
        return out;
    }

    // ---- depreciation and its forecast

    private ReportDocument depreciation(FinanceInsights.Scope s, Period period) {
        Map<String, Object> p = params(s, period);
        p.put("fromKey", key(period.from().minusDays(1)));
        p.put("toKey", key(period.to()));
        p.put("fromEnd", period.from().minusDays(1).equals(YearMonth.from(period.from().minusDays(1)).atEndOfMonth()));
        p.put("toEnd", period.to().equals(YearMonth.from(period.to()).atEndOfMonth()));
        TableBuilder t = new TableBuilder("Depreciation charged", ReportLayouts.FIN_DEPRECIATION);
        BigDecimal[] total = {BigDecimal.ZERO};
        cs.sql("SELECT r.number, r.year, r.month, a.code, a.name AS asset_name, c.name AS category_name, b.name AS branch_name, l.kind, l.months,"
                        + " l.amount, l.nbv_after FROM depreciation_line l JOIN depreciation_run r ON r.id = l.run_id"
                        + " JOIN book bk ON bk.id = r.book_id AND bk.type = 'ACCOUNTING' JOIN asset a ON a.id = l.asset_id"
                        + " JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id"
                        + " WHERE r.status = 'POSTED' AND r.deleted_at IS NULL AND l.deleted_at IS NULL"
                        + " AND (r.year * 12 + r.month > :fromKey OR (r.year * 12 + r.month = :fromKey AND NOT :fromEnd))"
                        + " AND (r.year * 12 + r.month < :toKey OR (r.year * 12 + r.month = :toKey AND :toEnd)) AND " + s.where()
                        + " ORDER BY r.year, r.month, a.code LIMIT " + MAX_ROWS)
                .params(p).list(r -> {
                    total[0] = total[0].add((BigDecimal) r.get(9));
                    t.row(r.get(0), MONTH.format(YearMonth.of(((Number) r.get(1)).intValue(), ((Number) r.get(2)).intValue())), r.get(3), r.get(4),
                            r.get(5), r.get(6), label(r.getString(7)), r.get(8), r.get(9), r.get(10));
                    return null;
                });
        return doc("Depreciation schedule", List.of(periodFact(period), new Fact("Charged", money(total[0]))), t);
    }

    private ReportDocument forecast(FinanceInsights.Scope s, FinanceSettings fs) {
        TableBuilder t = new TableBuilder("Forecast to the end of life", ReportLayouts.FIN_FORECAST);
        Book acc = Book.query(cs.getEm()).where(Book._type, Book.Type.ACCOUNTING).andWhereIsNull(Book._deletedAt).execute();
        if (acc == null) return doc("Depreciation forecast", List.of(), t);
        List<UUID> ids = cs.sql("SELECT ab.id FROM asset_book ab JOIN asset a ON a.id = ab.asset_id WHERE ab.book_id = :book AND ab.deleted_at IS NULL"
                        + " AND ab.capitalised AND ab.status = 'ACTIVE' AND ab.method IN ('STRAIGHT_LINE', 'REDUCING_BALANCE') AND " + s.where()
                        + " ORDER BY a.code, a.name").params(s.params()).param("book", acc.getId()).list(r -> (UUID) r.get(0));
        Map<Integer, BigDecimal> totals = new TreeMap<>();
        int rows = 0;
        for (List<UUID> chunk : chunks(ids)) {
            List<AssetBook> books = AssetBook.query(cs.getEm()).whereIn(AssetBook._id, chunk).list();
            Map<UUID, String[]> labels = new HashMap<>();
            cs.sql("SELECT a.id, a.code, a.name AS asset_name, c.name AS category_name FROM asset a JOIN asset_category c ON c.id = a.category_id"
                            + " WHERE a.id IN (:ids)").param("ids", books.stream().map(AssetBook::getAssetId).toList())
                    .list(r -> labels.put((UUID) r.get(0), new String[]{r.getString(1), r.getString(2), r.getString(3)}));
            books.sort(Comparator.comparing(b -> String.valueOf(labels.getOrDefault(b.getAssetId(), new String[]{""})[0])));
            for (AssetBook ab : books) {
                List<FinanceInsights.ScheduleLine> lines = FinanceInsights.project(DepreciationRunService.state(ab),
                        ab.getAccumulated().add(ab.getImpairment()), ab.getResidual(), fs.getConvention(), fs.getFyStartMonth());
                Map<Integer, BigDecimal> charge = new TreeMap<>();
                Map<Integer, BigDecimal> nbv = new TreeMap<>();
                for (FinanceInsights.ScheduleLine l : lines) {
                    charge.merge(l.month().getYear(), l.charge(), BigDecimal::add);
                    nbv.put(l.month().getYear(), l.nbv());
                }
                String[] lab = labels.getOrDefault(ab.getAssetId(), new String[]{null, null, null});
                for (Map.Entry<Integer, BigDecimal> e : charge.entrySet()) {
                    totals.merge(e.getKey(), e.getValue(), BigDecimal::add);
                    if (rows++ < MAX_ROWS) t.row(lab[0], lab[1], lab[2], label(ab.getMethod().name()), String.valueOf(e.getKey()), e.getValue(), nbv.get(e.getKey()));
                }
            }
        }
        TableBuilder y = new TableBuilder("By year", ReportLayouts.FIN_FORECAST);
        totals.forEach((year, sum) -> y.row(null, "All assets", null, null, String.valueOf(year), sum, null));
        return new ReportDocument("Depreciation forecast", orgName(), List.of(new Fact("Assets", String.valueOf(ids.size())),
                new Fact("Convention", label(fs.getConvention().name()))), List.of(y.build(), t.build()));
    }

    // ---- registers

    private ReportDocument nbvRegister(FinanceInsights.Scope s, LocalDate date) {
        TableBuilder t = new TableBuilder("Net book value as at " + DAY.format(date), ReportLayouts.FIN_NBV_REGISTER);
        BigDecimal cost = BigDecimal.ZERO;
        BigDecimal acc = BigDecimal.ZERO;
        BigDecimal nbv = BigDecimal.ZERO;
        List<FinanceInsights.AsAt> rows = insights.asAt(date, s);
        int n = 0;
        for (FinanceInsights.AsAt a : rows) {
            cost = cost.add(a.cost());
            acc = acc.add(a.accumulated());
            nbv = nbv.add(a.nbv());
            if (n++ < MAX_ROWS) t.row(a.code(), a.name(), a.category(), a.branch(), a.inService() == null ? null : DAY.format(a.inService()), a.cost(),
                    a.accumulated(), a.nbv());
        }
        t.row("Total", null, null, null, null, cost, acc, nbv);
        return doc("Net book value register", List.of(new Fact("As at", DAY.format(date)), new Fact("Assets", String.valueOf(rows.size())),
                new Fact("Net book value", money(nbv))), t);
    }

    private ReportDocument additionsDisposals(FinanceInsights.Scope s, Period period) {
        Map<String, Object> p = params(s, period);
        TableBuilder add = new TableBuilder("Additions", ReportLayouts.FIN_ADDITIONS);
        BigDecimal[] added = {BigDecimal.ZERO};
        cs.sql("SELECT ab.in_service_date AS d, a.code, a.name AS asset_name, c.name AS category_name, b.name AS branch_name, 'New asset' AS kind,"
                        + " COALESCE((SELECT CAST(v.old_values ->> 'cost' AS numeric) FROM value_adjustment v WHERE v.asset_book_id = ab.id"
                        + " AND v.deleted_at IS NULL AND v.type <> 'OPENING_BALANCE' ORDER BY v.effective_date, v.created_at LIMIT 1), ab.cost) AS amount"
                        + " FROM asset_book ab JOIN book bk ON bk.id = ab.book_id AND bk.type = 'ACCOUNTING' JOIN asset a ON a.id = ab.asset_id"
                        + " JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id"
                        + " WHERE ab.deleted_at IS NULL AND ab.capitalised AND ab.in_service_date BETWEEN :from AND :to AND " + s.where()
                        + " UNION ALL SELECT v.effective_date AS d, a.code, a.name AS asset_name, c.name AS category_name, b.name AS branch_name,"
                        + " 'Addition' AS kind, v.amount FROM value_adjustment v JOIN asset_book ab ON ab.id = v.asset_book_id"
                        + " JOIN book bk ON bk.id = ab.book_id AND bk.type = 'ACCOUNTING' JOIN asset a ON a.id = ab.asset_id"
                        + " JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id"
                        + " WHERE v.deleted_at IS NULL AND v.type = 'ADDITION' AND v.effective_date BETWEEN :from AND :to AND " + s.where()
                        + " ORDER BY 1, 2 LIMIT " + MAX_ROWS)
                .params(p).list(r -> {
                    BigDecimal amount = (BigDecimal) r.get(6);
                    added[0] = added[0].add(amount == null ? BigDecimal.ZERO : amount);
                    LocalDate d = FinanceInsights.localDate(r.get(0));
                    add.row(d == null ? null : DAY.format(d), r.get(1), r.get(2), r.get(3), r.get(4), r.get(5), amount);
                    return null;
                });
        TableBuilder out = new TableBuilder("Disposals", ReportLayouts.FIN_DISPOSALS);
        BigDecimal[] gain = {BigDecimal.ZERO};
        BigDecimal[] proceeds = {BigDecimal.ZERO};
        cs.sql("SELECT d.number, d.disposal_date, a.code, a.name AS asset_name, d.method, d.buyer, i.proceeds_share, i.nbv_at_disposal,"
                        + " i.gain_loss_accounting FROM disposal_item i JOIN disposal d ON d.id = i.disposal_id JOIN asset a ON a.id = i.asset_id"
                        + " WHERE d.status = 'EXECUTED' AND d.deleted_at IS NULL AND i.deleted_at IS NULL AND d.disposal_date BETWEEN :from AND :to AND "
                        + s.where() + " ORDER BY d.disposal_date, d.number, a.code LIMIT " + MAX_ROWS)
                .params(p).list(r -> {
                    BigDecimal g = (BigDecimal) r.get(8);
                    BigDecimal pr = (BigDecimal) r.get(6);
                    if (g != null) gain[0] = gain[0].add(g);
                    if (pr != null) proceeds[0] = proceeds[0].add(pr);
                    LocalDate d = FinanceInsights.localDate(r.get(1));
                    out.row(r.get(0), d == null ? null : DAY.format(d), r.get(2), r.get(3), label(r.getString(4)), r.get(5), pr, r.get(7), g);
                    return null;
                });
        return new ReportDocument("Additions and disposals", orgName(), List.of(periodFact(period), new Fact("Additions", money(added[0])),
                new Fact("Disposal proceeds", money(proceeds[0])), new Fact("Gain or loss", money(gain[0]))), List.of(add.build(), out.build()));
    }

    private ReportDocument capitalAllowance(Period period, String title) {
        int year = period.to().getYear();
        TableBuilder t = new TableBuilder("Year of assessment " + year, ReportLayouts.FIN_CAPITAL_ALLOWANCE);
        BigDecimal[] allowance = {BigDecimal.ZERO};
        cs.sql("SELECT p.gra_class, p.name, y.opening_wdv, y.additions, y.disposal_proceeds, y.allowance, y.balancing_charge, y.closing_wdv, y.status,"
                        + " y.repairs_added, y.basis_days, y.allowance_note"
                        + " FROM tax_pool_year y JOIN tax_pool p ON p.id = y.pool_id WHERE y.year = :year AND y.deleted_at IS NULL AND p.deleted_at IS NULL"
                        + " ORDER BY p.gra_class, p.name")
                .param("year", year).list(r -> {
                    allowance[0] = allowance[0].add((BigDecimal) r.get(5));
                    String note = "SMALL_POOL".equals(r.getString(11)) ? "Small pool, in full" : "POOL_EMPTIED".equals(r.getString(11)) ? "Pool emptied, in full" : null;
                    t.row(label(r.getString(0)), r.get(1), r.get(2), r.get(3), r.get(4), r.get(9), r.get(10) == null ? null : String.valueOf(r.get(10)),
                            r.get(5), r.get(6), r.get(7), note, label(r.getString(8)));
                    return null;
                });
        return doc(title, List.of(new Fact("Year of assessment", String.valueOf(year)), new Fact("Capital allowance", money(allowance[0]))), t);
    }

    private ReportDocument revaluations(FinanceInsights.Scope s, Period period) {
        TableBuilder t = new TableBuilder("Revaluations and impairments", ReportLayouts.FIN_REVALUATIONS);
        cs.sql("SELECT v.effective_date, v.type, a.code, a.name AS asset_name, v.valuer, CAST(v.old_values AS text) AS old_values,"
                        + " CAST(v.new_values AS text) AS new_values FROM value_adjustment v JOIN asset_book ab ON ab.id = v.asset_book_id"
                        + " JOIN book bk ON bk.id = ab.book_id AND bk.type = 'ACCOUNTING' JOIN asset a ON a.id = ab.asset_id"
                        + " WHERE v.deleted_at IS NULL AND v.type IN ('REVALUATION', 'IMPAIRMENT', 'IMPAIRMENT_REVERSAL')"
                        + " AND v.effective_date BETWEEN :from AND :to AND " + s.where() + " ORDER BY v.effective_date, a.code LIMIT " + MAX_ROWS)
                .params(params(s, period)).list(r -> {
                    BigDecimal before = nbv(r.getString(5));
                    BigDecimal after = nbv(r.getString(6));
                    LocalDate d = FinanceInsights.localDate(r.get(0));
                    t.row(d == null ? null : DAY.format(d), label(r.getString(1)), r.get(2), r.get(3), r.get(4), before, after, after.subtract(before));
                    return null;
                });
        return doc("Revaluation and impairment register", List.of(periodFact(period)), t);
    }

    private ReportDocument nonCapitalised(FinanceInsights.Scope s) {
        TableBuilder t = new TableBuilder("Below the capitalisation threshold", ReportLayouts.FIN_NON_CAPITALISED);
        BigDecimal[] total = {BigDecimal.ZERO};
        cs.sql("SELECT a.code, a.name AS asset_name, c.name AS category_name, b.name AS branch_name, a.acquisition_date, ab.cost FROM asset_book ab"
                        + " JOIN book bk ON bk.id = ab.book_id AND bk.type = 'ACCOUNTING' JOIN asset a ON a.id = ab.asset_id"
                        + " JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id"
                        + " WHERE ab.deleted_at IS NULL AND NOT ab.capitalised AND ab.status <> 'DISPOSED' AND a.deleted_at IS NULL"
                        + " AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND " + s.where() + " ORDER BY c.name, a.code LIMIT " + MAX_ROWS)
                .params(s.params()).list(r -> {
                    total[0] = total[0].add((BigDecimal) r.get(5));
                    LocalDate d = FinanceInsights.localDate(r.get(4));
                    t.row(r.get(0), r.get(1), r.get(2), r.get(3), d == null ? null : DAY.format(d), r.get(5));
                    return null;
                });
        FinanceSettings fs = settings.current(CurrentUser.organisationId());
        return doc("Non-capitalised items", List.of(new Fact("Threshold", money(fs.getCapThreshold())), new Fact("Total cost", money(total[0]))), t);
    }

    // ---- reconciliation

    private ReportDocument reconciliation(FinanceInsights.Scope s, Period period) {
        TableBuilder t = new TableBuilder("Reconciliation", ReportLayouts.FIN_RECONCILIATION);
        Map<String, Object> p = params(s, period);
        // the register against the books: what each says the capitalised assets cost
        Object[] reg = cs.sql("SELECT count(*) AS n, COALESCE(sum(a.acquisition_cost), 0) AS cost, COALESCE(sum(ab.cost), 0) AS book_cost"
                        + " FROM asset_book ab JOIN book bk ON bk.id = ab.book_id AND bk.type = 'ACCOUNTING' JOIN asset a ON a.id = ab.asset_id"
                        + " WHERE ab.deleted_at IS NULL AND ab.capitalised AND ab.status <> 'DISPOSED' AND a.deleted_at IS NULL"
                        + " AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND " + s.where())
                .params(s.params()).list(r -> new Object[]{r.get(0), r.get(1), r.get(2)}).getFirst();
        BigDecimal regCost = (BigDecimal) reg[1];
        BigDecimal bookCost = (BigDecimal) reg[2];
        t.row("Capitalised assets on the register (" + reg[0] + "): cost", regCost, bookCost, null, bookCost.subtract(regCost));
        // the period's book movements against the journal lines they wrote
        Map<UUID, Who> who = new HashMap<>();
        Move total = new Move();
        movements(s, period, who).values().forEach(total::add);
        BigDecimal journalDep = journal(s, p, "DEPRECIATION_EXPENSE", true);
        t.row("Depreciation charged in the period", null, total.depreciation, journalDep, journalDep.subtract(total.depreciation));
        BigDecimal bookGain = cs.sql("SELECT COALESCE(sum(i.gain_loss_accounting), 0) FROM disposal_item i JOIN disposal d ON d.id = i.disposal_id"
                        + " JOIN asset a ON a.id = i.asset_id WHERE d.status = 'EXECUTED' AND d.deleted_at IS NULL AND i.deleted_at IS NULL"
                        + " AND d.disposal_date BETWEEN :from AND :to AND " + s.where())
                .params(p).scalar(BigDecimal.class);
        BigDecimal journalGain = journal(s, p, "DISPOSAL_GAIN_LOSS", false);
        t.row("Gain or loss on disposals", null, bookGain, journalGain, journalGain.subtract(bookGain));
        BigDecimal journalAdd = cs.sql("SELECT COALESCE(sum(j.debit - j.credit), 0) FROM journal_line j JOIN asset a ON a.id = j.asset_id"
                        + " WHERE j.deleted_at IS NULL AND j.account_role = 'ASSET_COST' AND j.source_type = 'ADDITION'"
                        + " AND j.line_date BETWEEN :from AND :to AND " + s.where())
                .params(p).scalar(BigDecimal.class);
        BigDecimal bookAdd = cs.sql("SELECT COALESCE(sum(v.amount), 0) FROM value_adjustment v JOIN asset a ON a.id = v.asset_id"
                        + " JOIN book bk ON bk.id = v.book_id AND bk.type = 'ACCOUNTING' WHERE v.deleted_at IS NULL AND v.type = 'ADDITION'"
                        + " AND v.effective_date BETWEEN :from AND :to AND " + s.where())
                .params(p).scalar(BigDecimal.class);
        t.row("Additions by value adjustment", null, bookAdd, journalAdd, journalAdd.subtract(bookAdd));
        t.row("Fixed asset schedule: movements not explained", null, total.difference(), null, total.difference());
        Object[] unexported = cs.sql("SELECT count(*) AS n, COALESCE(sum(j.debit), 0) AS debits FROM journal_line j"
                        + " WHERE j.deleted_at IS NULL AND j.export_id IS NULL AND j.line_date <= :to")
                .param("to", period.to()).list(r -> new Object[]{r.get(0), r.get(1)}).getFirst();
        t.row("Journal lines not yet exported (" + unexported[0] + "): debits", null, null, unexported[1], null);
        return doc("Reconciliation", List.of(periodFact(period)), t);
    }

    /** The journal's net amount on a role in the period: debits less credits, or credits less debits. */
    private BigDecimal journal(FinanceInsights.Scope s, Map<String, Object> p, String role, boolean debitSide) {
        BigDecimal v = cs.sql("SELECT COALESCE(sum(" + (debitSide ? "j.debit - j.credit" : "j.credit - j.debit") + "), 0) FROM journal_line j"
                        + " JOIN asset a ON a.id = j.asset_id WHERE j.deleted_at IS NULL AND j.account_role = :role"
                        + " AND j.line_date BETWEEN :from AND :to AND " + s.where())
                .params(p).param("role", role).scalar(BigDecimal.class);
        return v == null ? BigDecimal.ZERO : v;
    }

    // ---- helpers

    private static Map<String, Object> params(FinanceInsights.Scope s, Period period) {
        Map<String, Object> p = new HashMap<>(s.params());
        p.put("from", period.from());
        p.put("to", period.to());
        return p;
    }

    private static int key(LocalDate d) {
        return d.getYear() * 12 + d.getMonthValue();
    }

    private static BigDecimal nbv(String snapshot) {
        if (snapshot == null) return BigDecimal.ZERO;
        JsonNode n = JournalWriter.JSON.readTree(snapshot);
        JsonNode v = n.get("nbv");
        return v == null || v.isNull() ? BigDecimal.ZERO : v.decimalValue();
    }

    private static List<List<UUID>> chunks(List<UUID> ids) {
        List<List<UUID>> out = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += 500) out.add(ids.subList(i, Math.min(ids.size(), i + 500)));
        return out;
    }

    private ReportDocument doc(String title, List<Fact> facts, TableBuilder t) {
        return new ReportDocument(title, orgName(), facts, List.of(t.build()));
    }

    private static Fact periodFact(Period p) {
        return new Fact("Period", DAY.format(p.from()) + " to " + DAY.format(p.to()));
    }

    private String orgName() {
        return organisations.current().getName();
    }

    static String label(String code) {
        if (code == null || code.isEmpty()) return code;
        String s = code.replace('_', ' ').toLowerCase(Locale.ROOT);
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    static String money(BigDecimal v) {
        return v == null ? "" : String.format(Locale.ENGLISH, "%,.2f", v);
    }
}
