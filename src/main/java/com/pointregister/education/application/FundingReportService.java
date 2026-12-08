package com.pointregister.education.application;

import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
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
 * The funding report (FUNDING_REPORT): what each funding source (government, capitation grant, PTA, a donor, the
 * school's own funds) paid for, read from the register's {@code funding_source} and {@code donor_name} fields of the
 * Education assets still on the register. By source and donor: how many, their cost by currency, by school and by
 * category; assets with no funding source are counted as "Not recorded" (with their donor's name when one is given). {@code from}/{@code to} keep the assets acquired
 * in that period.
 */
@Service
@Transactional(readOnly = true)
public class FundingReportService {
    static final String FEATURE = "FUNDING_REPORT";
    static final String NOT_RECORDED = "Not recorded";

    private final CrudService cs;
    private final EduScope scope;

    public FundingReportService(CrudService cs, EduScope scope) {
        this.cs = cs;
        this.scope = scope;
    }

    /** {@code cost}: the acquisition cost by currency; {@code noCost}: assets with no cost recorded. */
    public record SourceLine(String source, String donorName, int assets, Map<String, BigDecimal> cost, int noCost) {
    }

    public record SchoolLine(UUID branchId, String branchName, String source, int assets, Map<String, BigDecimal> cost) {
    }

    public record CategoryLine(String categoryCode, String categoryName, String source, int assets, Map<String, BigDecimal> cost) {
    }

    public record FundingReport(LocalDate from, LocalDate to, OffsetDateTime generatedAt, int assets, Map<String, BigDecimal> cost,
                                List<SourceLine> sources, List<SchoolLine> schools, List<CategoryLine> categories) {
    }

    /**
     * {@code GET /education/funding?branchId=&sector=&from=&to=}: {@code from} not after today, {@code to} not before
     * {@code from} (a {@code to} after today reaches today). 400 {@code PERIOD_INVALID}, {@code DATE_IN_FUTURE};
     * 404 {@code BRANCH_NOT_FOUND}.
     */
    public FundingReport report(UUID branchId, String sector, LocalDate from, LocalDate to) {
        scope.require(FEATURE, "Funding report");
        LocalDate today = AppTime.today();
        if (from != null) EduRules.notFuture(from, today, "The start of the period");
        if (to != null && to.isAfter(today)) to = today;
        if (from != null && to != null && to.isBefore(from)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "The period ends before it starts.", "PERIOD_INVALID");
        }
        if (!scope.educationShown(sector)) {
            if (branchId != null) scope.scope(branchId, null, new HashMap<>());
            return new FundingReport(from, to, AppTime.now(), 0, Map.of(), List.of(), List.of(), List.of());
        }
        Map<String, Object> p = new HashMap<>();
        String where = scope.scope(branchId, sector, p);
        var q = cs.sql("""
                        SELECT nullif(btrim(a.attributes ->> 'funding_source'), ''), nullif(btrim(a.attributes ->> 'donor_name'), ''),
                               a.branch_id, b.name, c.code, c.name, a.currency, a.acquisition_cost
                        FROM asset a JOIN branch b ON b.id = a.branch_id JOIN asset_category c ON c.id = a.category_id
                        WHERE a.organisation_id = :org AND a.deleted_at IS NULL AND a.sector_code = 'EDUCATION'
                          AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')""" + where
                        + (from == null ? "" : " AND a.acquisition_date >= :from")
                        + (to == null ? "" : " AND a.acquisition_date <= :to"))
                .param("org", CurrentUser.organisationId());
        p.forEach(q::param);
        if (from != null) q.param("from", from);
        if (to != null) q.param("to", to);
        record Row(String source, String donor, UUID branchId, String branchName, String catCode, String catName, String currency, BigDecimal cost) {
        }
        List<Row> rows = q.list(r -> new Row(r.getString(0), r.getString(1), (UUID) r.get(2), r.getString(3), r.getString(4), r.getString(5),
                r.getString(6), EduScope.decimal(r.get(7))));

        Map<String, BigDecimal> total = new TreeMap<>();
        Map<List<String>, int[]> srcCount = new TreeMap<>(KEY_ORDER);
        Map<List<String>, Map<String, BigDecimal>> srcCost = new HashMap<>();
        Map<List<String>, SchoolLine> schools = new TreeMap<>(KEY_ORDER);
        Map<List<String>, CategoryLine> cats = new TreeMap<>(KEY_ORDER);
        Map<List<String>, String> donors = new HashMap<>();
        for (Row r : rows) {
            String source = r.source() == null ? NOT_RECORDED : r.source();
            List<String> key = Arrays.asList(source, r.donor() == null ? "" : r.donor().toLowerCase(Locale.ROOT));
            int[] n = srcCount.computeIfAbsent(key, k -> new int[2]);
            n[0]++;
            Map<String, BigDecimal> c = srcCost.computeIfAbsent(key, k -> new TreeMap<>());
            if (r.cost() == null) n[1]++;
            else {
                c.merge(r.currency(), r.cost(), BigDecimal::add);
                total.merge(r.currency(), r.cost(), BigDecimal::add);
            }
            donors.putIfAbsent(key, r.donor());

            List<String> sk = List.of(r.branchName(), source, r.branchId().toString());
            SchoolLine s = schools.get(sk);
            Map<String, BigDecimal> sc = s == null ? new TreeMap<>() : new TreeMap<>(s.cost());
            if (r.cost() != null) sc.merge(r.currency(), r.cost(), BigDecimal::add);
            schools.put(sk, new SchoolLine(r.branchId(), r.branchName(), source, (s == null ? 0 : s.assets()) + 1, sc));

            List<String> ck = List.of(r.catName(), source, r.catCode());
            CategoryLine cl = cats.get(ck);
            Map<String, BigDecimal> cc = cl == null ? new TreeMap<>() : new TreeMap<>(cl.cost());
            if (r.cost() != null) cc.merge(r.currency(), r.cost(), BigDecimal::add);
            cats.put(ck, new CategoryLine(r.catCode(), r.catName(), source, (cl == null ? 0 : cl.assets()) + 1, cc));
        }
        List<SourceLine> sources = new ArrayList<>();
        srcCount.forEach((k, n) -> sources.add(new SourceLine(k.get(0), donors.get(k), n[0], srcCost.get(k), n[1])));
        return new FundingReport(from, to, AppTime.now(), rows.size(), total, sources, List.copyOf(schools.values()), List.copyOf(cats.values()));
    }

    private static final Comparator<List<String>> KEY_ORDER = (a, b) -> {
        for (int i = 0; i < Math.min(a.size(), b.size()); i++) {
            boolean na = NOT_RECORDED.equals(a.get(i)), nb = NOT_RECORDED.equals(b.get(i));
            if (na != nb) return na ? 1 : -1;
            int c = String.CASE_INSENSITIVE_ORDER.compare(a.get(i), b.get(i));
            if (c != 0) return c;
        }
        return Integer.compare(a.size(), b.size());
    };
}
