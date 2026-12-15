package com.pointregister.publicsector.application;

import com.pointregister.access.application.AccessService;
import com.pointregister.access.application.BranchScope;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.finance.application.DisposalService;
import com.pointregister.finance.domain.Disposal;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.organisation.application.OrgCounters;
import com.pointregister.organisation.application.OrganisationService;
import com.pointregister.publicsector.domain.BoardSurvey;
import com.pointregister.publicsector.domain.BoardSurveyItem;
import com.pointregister.publicsector.domain.EmbossingCheck;
import com.pointregister.records.PagedResult;
import com.pointregister.report.application.ReportDocument;
import com.pointregister.report.application.ReportLayouts;
import com.pointregister.report.application.ReportWriter;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * The Public Sector pack (Phase 9): the PFM Act register (PFM_REGISTER), GV vehicles and embossing checks (GV_PLATES),
 * the Auditor-General's audit pack (AUDIT_PACK) and the board of survey (BOARD_OF_SURVEY). Each answers 404
 * FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@Service
@Transactional(readOnly = true, noRollbackFor = ApiError.class)
public class PublicSectorService {
    static final String SECTOR = "PUBLIC_SECTOR";
    private static final int MAX_ROWS = 5000;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
    private static final String VEHICLES = "(SELECT c.id FROM asset_category c JOIN asset_category top ON c.path <@ top.path"
            + " WHERE top.sector_code = 'PUBLIC_SECTOR' AND top.code = 'VEHICLES' AND top.deleted_at IS NULL)";
    /** The accounting book's figures of an asset, when the books have it. */
    private static final String BOOK = "(SELECT ab.cost, ab.accumulated, ab.nbv FROM asset_book ab JOIN book bk ON bk.id = ab.book_id"
            + " WHERE ab.asset_id = a.id AND bk.type = 'ACCOUNTING' AND ab.deleted_at IS NULL LIMIT 1)";

    private final CrudService cs;
    private final AccessService access;
    private final BranchService branches;
    private final SectorFeatures features;
    private final AssetLedger ledger;
    private final OrgCounters counters;
    private final OrganisationService organisations;
    private final DisposalService disposals;
    private final com.pointregister.finance.application.FinanceSettingsService financeSettings;

    public PublicSectorService(CrudService cs, AccessService access, BranchService branches, SectorFeatures features, AssetLedger ledger,
                               OrgCounters counters, OrganisationService organisations, DisposalService disposals,
                               com.pointregister.finance.application.FinanceSettingsService financeSettings) {
        this.financeSettings = financeSettings;
        this.cs = cs;
        this.access = access;
        this.branches = branches;
        this.features = features;
        this.ledger = ledger;
        this.counters = counters;
        this.organisations = organisations;
        this.disposals = disposals;
    }

    // ---- views and requests

    public record RegisterLine(UUID assetId, String code, String name, String pfmClass, String embossedNumber, UUID branchId, String branchName,
                               String location, LocalDate acquiredOn, String fundingSource, BigDecimal cost, BigDecimal depreciation, BigDecimal nbv,
                               String condition, String custodianName, String status, String serialNumber, String usage, String cagdStatus,
                               String cagdCondition) {
    }

    public record ClassTotal(String pfmClass, int assets, BigDecimal cost, BigDecimal depreciation, BigDecimal nbv) {
    }

    public record FundingTotal(String fundingSource, int assets, BigDecimal cost) {
    }

    public record PfmRegister(List<ClassTotal> classes, List<FundingTotal> funding, PagedResult<RegisterLine> page) {
    }

    public record Vehicle(UUID assetId, String code, String name, UUID branchId, String branchName, String gvPlate, String chassisNumber,
                          LocalDate insuranceExpiry, LocalDate roadworthyExpiry, String status, List<PublicSectorRules.VehicleFlag> flags) {
    }

    public record Vehicles(int vehicles, Map<PublicSectorRules.VehicleFlag, Integer> flagged, List<Vehicle> items) {
    }

    public record EmbossingLine(UUID assetId, String code, String name, UUID branchId, String branchName, String embossedNumber,
                                LocalDate lastCheckedOn, EmbossingCheck.Result lastResult, String lastNumberSeen, PublicSectorRules.EmbossingState state) {
    }

    public record Embossing(int assets, Map<PublicSectorRules.EmbossingState, Integer> states, PagedResult<EmbossingLine> page) {
    }

    public record CheckIn(UUID assetId, String numberSeen, EmbossingCheck.Result result, String note) {
    }

    public record Checks(LocalDate checkedOn, String checkedBy, List<CheckIn> checks) {
    }

    public record CheckResult(UUID assetId, boolean saved, EmbossingCheck.Result result, String error, String message) {
    }

    public record ChecksSaved(int saved, int mismatched, int refused, List<CheckResult> results) {
    }

    public record CheckView(UUID id, UUID assetId, LocalDate checkedOn, String numberSeen, EmbossingCheck.Result result, String checkedBy, String note,
                            String createdBy) {
    }

    /**
     * A board: at least the chair and two members, the technically qualified one among them ({@code technicalMember})
     * and, if one sits on it, the one member from the department surveyed ({@code departmentMember}).
     */
    public record SurveyIn(Long version, String title, UUID branchId, LocalDate convenedOn, String chair, List<String> members, List<UUID> assetIds,
                           Boolean allAssets, String summary, String technicalMember, String departmentMember) {
    }

    /**
     * {@code clearConditionSeen}: back to not recorded. The recommendation follows the finding and is not cleared on its
     * own. {@code cause}: why it is in this state (fair wear and tear or another); {@code estimatedValue}: its market
     * value, needed for an auction.
     */
    public record ItemIn(Long version, BoardSurveyItem.Finding finding, BoardSurveyItem.Recommendation recommendation, String conditionSeen, String note,
                         Boolean clearConditionSeen, BoardSurveyItem.Cause cause, BigDecimal estimatedValue) {
    }

    public record ItemView(UUID id, UUID assetId, String code, String name, String embossedNumber, BoardSurveyItem.Finding finding,
                           BoardSurveyItem.Recommendation recommendation, String conditionSeen, String note, UUID disposalId, String disposalNumber,
                           long version, BoardSurveyItem.Cause cause, BigDecimal estimatedValue, String location, LocalDate acquiredOn, BigDecimal cost,
                           BigDecimal nbv) {
    }

    public record SurveyLine(UUID id, String number, String title, UUID branchId, String branchName, LocalDate convenedOn, String chair,
                             List<String> members, BoardSurvey.Status status, int assets, int recorded, Map<String, Integer> recommendations,
                             OffsetDateTime submittedAt, OffsetDateTime approvedAt, String summary, String createdBy, long version,
                             String technicalMember, String departmentMember) {
    }

    public record SurveyDetail(SurveyLine survey, List<ItemView> items) {
    }

    public record Document(String fileName, String contentType, byte[] bytes) {
    }

    // ---- the PFM Act register

    /**
     * {@code GET /public-sector/pfm-register}: the register in the PFM Act's terms: each asset's PFM class, embossed
     * number, place, acquisition, funding source, cost, depreciation and book value (the accounting book) and condition;
     * with the totals by class and by funding source.
     */
    public PfmRegister pfmRegister(UUID branchId, String sector, String pfmClass, String funding, Pageable pageable) {
        require("PFM_REGISTER", "PFM register");
        List<RegisterLine> all = registerLines(branchId, sector, null);
        List<RegisterLine> shown = all.stream()
                .filter(l -> matches(pfmClass, l.pfmClass()))
                .filter(l -> matches(funding, l.fundingSource()))
                .toList();
        return new PfmRegister(classTotals(all), fundingTotals(all), Pagination.page(shown, pageable));
    }

    /** {@code GET /public-sector/pfm-register/export}: the register (PDF or Excel), a table per PFM class after their totals. */
    public Document pfmRegisterExport(UUID branchId, String sector, ReportWriter.Format format) {
        require("PFM_REGISTER", "PFM register");
        List<RegisterLine> all = registerLines(branchId, sector, null);
        List<ReportDocument.Table> tables = new ArrayList<>();
        tables.add(summaryTable("Summary by PFM class", classTotals(all)));
        Map<String, List<RegisterLine>> byClass = new LinkedHashMap<>();
        all.forEach(l -> byClass.computeIfAbsent(l.pfmClass() == null ? "Not classed" : l.pfmClass(), k -> new ArrayList<>()).add(l));
        for (Map.Entry<String, List<RegisterLine>> e : ordered(byClass).entrySet()) {
            ReportDocument.TableBuilder t = new ReportDocument.TableBuilder(e.getKey(), ReportLayouts.PS_PFM_REGISTER);
            for (RegisterLine l : e.getValue()) {
                t.row(l.code(), l.name(), l.embossedNumber(), l.serialNumber(), l.location() == null ? l.branchName() : l.branchName() + ", " + l.location(),
                        l.acquiredOn() == null ? "" : DAY.format(l.acquiredOn()), l.fundingSource(), l.cost(), l.depreciation(), l.nbv(),
                        l.cagdStatus(), l.cagdCondition(), l.usage(), l.custodianName());
            }
            tables.add(t.build());
        }
        // land and buildings with the particulars of s.52(4): tenure, title, address, area, lease
        List<RegisterLine> landAndBuildings = all.stream().filter(l -> "Land".equals(l.pfmClass()) || "Buildings".equals(l.pfmClass())).toList();
        if (!landAndBuildings.isEmpty()) {
            Map<UUID, Map<String, String>> land = landParticulars(landAndBuildings.stream().map(RegisterLine::assetId).toList());
            ReportDocument.TableBuilder t = new ReportDocument.TableBuilder("Land and buildings (s.52(4))", ReportLayouts.PS_PFM_LAND);
            for (RegisterLine l : landAndBuildings) {
                Map<String, String> x = land.getOrDefault(l.assetId(), Map.of());
                t.row(l.code(), l.name(), label(x.get("land_tenure")), x.get("land_title_number"), x.get("digital_address"), x.get("area_acres"),
                        l.acquiredOn() == null ? "" : DAY.format(l.acquiredOn()), l.cost(), x.get("lessee") == null ? x.get("lease_expiry")
                                : x.get("lessee") + (x.get("lease_expiry") == null ? "" : " to " + x.get("lease_expiry")));
            }
            tables.add(t.build());
        }
        BigDecimal cost = sum(all, RegisterLine::cost);
        BigDecimal nbv = sum(all, RegisterLine::nbv);
        List<ReportDocument.Fact> facts = List.of(new ReportDocument.Fact("As at", DAY.format(AppTime.today())), scopeFact(branchId),
                new ReportDocument.Fact("Assets", String.valueOf(all.size())), new ReportDocument.Fact("Cost", money(cost)),
                new ReportDocument.Fact("Net book value", money(nbv)));
        // the statement of assets is signed by the Principal Spending Officer (s.80)
        ReportDocument doc = new ReportDocument("Register of assets (Public Financial Management Act, 2016)", organisations.current().getName(), facts, tables,
                null, null, false, List.of("Prepared by: Fixed Asset Coordinating Unit", "Head of finance", "Principal Spending Officer"));
        return document("pfm-register-" + AppTime.today(), doc, format);
    }

    private List<RegisterLine> registerLines(UUID branchId, String sector, String extra) {
        Map<String, Object> p = new HashMap<>();
        String where = scope(branchId, sector, p) + (extra == null ? "" : extra);
        record Row(UUID id, String code, String name, String cls, String emb, UUID branch, String branchName, String location, LocalDate acquired,
                   String funding, BigDecimal cost, BigDecimal dep, BigDecimal nbv, String cond, UUID custodian, String status, String serial, boolean wip) {
        }
        List<Row> rows = cs.sql("""
                        SELECT a.id AS id, a.code AS code, a.name AS name, a.attributes ->> 'pfm_class' AS cls, a.attributes ->> 'embossed_number' AS emb,
                               a.branch_id AS branch, b.name AS branch_name, l.name AS location, a.acquisition_date AS acquired,
                               a.attributes ->> 'funding_source' AS funding, COALESCE(bk.cost, a.acquisition_cost, 0) AS cost,
                               COALESCE(bk.accumulated, 0) AS dep, COALESCE(bk.nbv, a.acquisition_cost, 0) AS nbv, a.current_condition AS cond,
                               a.custodian_membership_id AS custodian, a.status AS status,
                               COALESCE(a.attributes ->> 'serial_number', a.attributes ->> 'chassis_number') AS serial,
                               (a.acquisition_type = 'CONSTRUCTED' AND a.in_service_date IS NULL) AS wip
                        FROM asset a JOIN branch b ON b.id = a.branch_id LEFT JOIN location l ON l.id = a.location_id
                        LEFT JOIN LATERAL\s""" + BOOK + """
                 bk ON true
                        WHERE a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')""" + where + " ORDER BY a.code LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> new Row((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), r.getString(4), (UUID) r.get(5), r.getString(6),
                        r.getString(7), localDate(r.get(8)), r.getString(9), (BigDecimal) r.get(10), (BigDecimal) r.get(11), (BigDecimal) r.get(12),
                        r.getString(13), (UUID) r.get(14), r.getString(15), r.getString(16), Boolean.TRUE.equals(r.get(17))));
        Map<UUID, String> names = access.memberNames(rows.stream().map(Row::custodian).filter(Objects::nonNull).distinct().toList());
        // the person assigned: name, staff number and position (CAGD)
        Map<UUID, String> staff = new HashMap<>();
        List<UUID> custodians = rows.stream().map(Row::custodian).filter(Objects::nonNull).distinct().toList();
        if (!custodians.isEmpty()) {
            cs.sql("SELECT id, staff_number, job_title FROM membership WHERE id IN (:ids)").param("ids", custodians)
                    .list(r -> staff.put((UUID) r.get(0), String.join(", ", java.util.stream.Stream.of(r.getString(1), r.getString(2))
                            .filter(x -> x != null && !x.isBlank()).toList())));
        }
        return rows.stream().map(r -> {
            String who = r.custodian() == null ? null : names.get(r.custodian());
            String details = r.custodian() == null ? "" : staff.getOrDefault(r.custodian(), "");
            return new RegisterLine(r.id(), r.code(), r.name(), r.cls(), r.emb(), r.branch(), r.branchName(), r.location(), r.acquired(),
                    r.funding(), r.cost(), r.dep(), r.nbv(), r.cond(), who == null || details.isEmpty() ? who : who + " (" + details + ")", r.status(),
                    r.serial(), r.custodian() == null ? "Pool" : "Assigned", PublicSectorRules.cagdStatus(r.status(), r.wip()),
                    PublicSectorRules.cagdCondition(r.status(), r.cond()));
        }).toList();
    }

    /** The land particulars kept on the assets (the Land pack's attributes). */
    private Map<UUID, Map<String, String>> landParticulars(List<UUID> assetIds) {
        Map<UUID, Map<String, String>> out = new HashMap<>();
        List<String> keys = List.of("land_tenure", "land_title_number", "digital_address", "area_acres", "lessee", "lease_expiry");
        StringBuilder select = new StringBuilder("SELECT id");
        keys.forEach(k -> select.append(", attributes ->> '").append(k).append("'"));
        cs.sql(select + " FROM asset WHERE id IN (:ids)").param("ids", assetIds).list(r -> {
            Map<String, String> m = new HashMap<>();
            for (int i = 0; i < keys.size(); i++) {
                String v = r.getString(i + 1);
                if (v != null && !v.isBlank()) m.put(keys.get(i), v);
            }
            out.put((UUID) r.get(0), m);
            return null;
        });
        return out;
    }

    /** A filter value: none given matches all; NONE matches those without one ("Not classed", "Not recorded"). */
    private static boolean matches(String filter, String value) {
        if (filter == null || filter.isBlank()) return true;
        if ("NONE".equalsIgnoreCase(filter.strip())) return value == null || value.isBlank();
        return filter.strip().equalsIgnoreCase(value);
    }

    private static List<ClassTotal> classTotals(List<RegisterLine> all) {
        Map<String, Object[]> t = new LinkedHashMap<>();
        for (String c : PublicSectorRules.PFM_CLASSES) t.put(c, new Object[]{0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO});
        for (RegisterLine l : all) {
            Object[] x = t.computeIfAbsent(l.pfmClass() == null ? "Not classed" : l.pfmClass(), k -> new Object[]{0, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO});
            x[0] = (int) x[0] + 1;
            x[1] = ((BigDecimal) x[1]).add(nz(l.cost()));
            x[2] = ((BigDecimal) x[2]).add(nz(l.depreciation()));
            x[3] = ((BigDecimal) x[3]).add(nz(l.nbv()));
        }
        List<ClassTotal> out = new ArrayList<>();
        t.forEach((k, x) -> {
            if ((int) x[0] > 0) out.add(new ClassTotal(k, (int) x[0], (BigDecimal) x[1], (BigDecimal) x[2], (BigDecimal) x[3]));
        });
        return out;
    }

    private static List<FundingTotal> fundingTotals(List<RegisterLine> all) {
        Map<String, Object[]> t = new TreeMap<>();
        for (RegisterLine l : all) {
            Object[] x = t.computeIfAbsent(l.fundingSource() == null ? "Not recorded" : l.fundingSource(), k -> new Object[]{0, BigDecimal.ZERO});
            x[0] = (int) x[0] + 1;
            x[1] = ((BigDecimal) x[1]).add(nz(l.cost()));
        }
        List<FundingTotal> out = new ArrayList<>();
        t.forEach((k, x) -> out.add(new FundingTotal(k, (int) x[0], (BigDecimal) x[1])));
        return out;
    }

    private static ReportDocument.Table summaryTable(String name, List<ClassTotal> classes) {
        ReportDocument.TableBuilder s = new ReportDocument.TableBuilder(name, ReportLayouts.PS_PFM_SUMMARY);
        classes.forEach(c -> s.row(c.pfmClass(), c.assets(), c.cost(), c.depreciation(), c.nbv()));
        return s.build();
    }

    private static <V> Map<String, V> ordered(Map<String, V> byClass) {
        Map<String, V> out = new LinkedHashMap<>();
        for (String c : PublicSectorRules.PFM_CLASSES) if (byClass.containsKey(c)) out.put(c, byClass.get(c));
        byClass.forEach(out::putIfAbsent);
        return out;
    }

    // ---- GV vehicles and embossing

    /**
     * {@code GET /public-sector/vehicles}: the GV vehicles in reach with their plate, chassis, insurance and roadworthy
     * expiry, and their flags (no plate, a plate not in the GV form, a plate or chassis on another vehicle, insurance or
     * roadworthy expired); with how many have each flag.
     */
    public Vehicles vehicles(UUID branchId, String sector, PublicSectorRules.VehicleFlag flag) {
        require("GV_PLATES", "GV vehicles");
        Map<String, Object> p = new HashMap<>();
        String where = scope(branchId, sector, p);
        LocalDate today = AppTime.today();
        record Row(UUID id, String code, String name, UUID branch, String branchName, String plate, String chassis, LocalDate ins, LocalDate rw,
                   String status) {
        }
        List<Row> rows = cs.sql("""
                        SELECT a.id AS id, a.code AS code, a.name AS name, a.branch_id AS branch, b.name AS branch_name, a.attributes ->> 'gv_plate' AS plate,
                               a.attributes ->> 'chassis_number' AS chassis, a.attributes ->> 'insurance_expiry' AS ins,
                               a.attributes ->> 'roadworthy_expiry' AS rw, a.status AS status
                        FROM asset a JOIN branch b ON b.id = a.branch_id
                        WHERE a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT') AND a.category_id IN\s""" + VEHICLES + where
                        + " ORDER BY a.code LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> new Row((UUID) r.get(0), r.getString(1), r.getString(2), (UUID) r.get(3), r.getString(4), r.getString(5), r.getString(6),
                        PublicSectorRules.date(r.getString(7)), PublicSectorRules.date(r.getString(8)), r.getString(9)));
        Set<String> dupPlates = PublicSectorRules.duplicates(rows.stream().map(Row::plate).toList());
        Set<String> dupChassis = PublicSectorRules.duplicates(rows.stream().map(Row::chassis).toList());
        List<Vehicle> all = rows.stream().map(r -> new Vehicle(r.id(), r.code(), r.name(), r.branch(), r.branchName(), r.plate(), r.chassis(), r.ins(),
                r.rw(), r.status(), PublicSectorRules.vehicle(r.plate(), r.ins(), r.rw(), dupPlates.contains(PublicSectorRules.plateKey(r.plate())),
                dupChassis.contains(PublicSectorRules.plateKey(r.chassis())), today))).toList();
        Map<PublicSectorRules.VehicleFlag, Integer> flagged = new EnumMap<>(PublicSectorRules.VehicleFlag.class);
        all.forEach(v -> v.flags().forEach(f -> flagged.merge(f, 1, Integer::sum)));
        return new Vehicles(all.size(), flagged, all.stream().filter(v -> flag == null || v.flags().contains(flag)).toList());
    }

    /**
     * {@code GET /public-sector/embossing}: the assets in reach with their embossed number and their last check, and where
     * each stands (not embossed, never checked, mismatch, illegible, missing, due (over 12 months), OK); with how many in
     * each. Filtered by a state and a search (code, name, embossed number).
     */
    public Embossing embossing(UUID branchId, String sector, PublicSectorRules.EmbossingState state, String q, Pageable pageable) {
        require("GV_PLATES", "Embossing checks");
        Map<String, Object> p = new HashMap<>();
        String where = scope(branchId, sector, p);
        LocalDate today = AppTime.today();
        List<EmbossingLine> all = cs.sql("""
                        SELECT a.id AS id, a.code AS code, a.name AS name, a.branch_id AS branch, b.name AS branch_name, a.attributes ->> 'embossed_number' AS emb,
                               k.checked_on AS checked_on, k.result AS result, k.number_seen AS seen, a.attributes ->> 'embossing_checked_on' AS field_checked
                        FROM asset a JOIN branch b ON b.id = a.branch_id
                        LEFT JOIN LATERAL (SELECT x.checked_on, x.result, x.number_seen FROM ps_embossing_check x WHERE x.asset_id = a.id AND x.deleted_at IS NULL
                             ORDER BY x.checked_on DESC, x.created_at DESC LIMIT 1) k ON true
                        WHERE a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')""" + where + " ORDER BY a.code LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> {
                    LocalDate checked = localDate(r.get(6));
                    EmbossingCheck.Result result = r.get(7) == null ? null : EmbossingCheck.Result.valueOf(r.getString(7));
                    // a check made before the pack (the Embossing last checked field) counts as a match on that day
                    LocalDate field = PublicSectorRules.date(r.getString(9));
                    if (checked == null && field != null) {
                        checked = field;
                        result = EmbossingCheck.Result.MATCH;
                    }
                    return new EmbossingLine((UUID) r.get(0), r.getString(1), r.getString(2), (UUID) r.get(3), r.getString(4), r.getString(5), checked,
                            result, r.getString(8), PublicSectorRules.embossing(r.getString(5), checked, result, today));
                });
        Map<PublicSectorRules.EmbossingState, Integer> states = new EnumMap<>(PublicSectorRules.EmbossingState.class);
        all.forEach(l -> states.merge(l.state(), 1, Integer::sum));
        String like = q == null || q.isBlank() ? null : q.strip().toLowerCase(Locale.ROOT);
        List<EmbossingLine> shown = all.stream().filter(l -> state == null || l.state() == state)
                .filter(l -> like == null || java.util.stream.Stream.of(l.code(), l.name(), l.embossedNumber())
                        .anyMatch(v -> v != null && v.toLowerCase(Locale.ROOT).contains(like)))
                .toList();
        return new Embossing(all.size(), states, Pagination.page(shown, pageable));
    }

    /**
     * {@code POST /public-sector/embossing-checks}: a round of embossing checks (at most 500), each saved on its own:
     * the number seen against the register's (MATCH or MISMATCH), or ILLEGIBLE or MISSING as the checker says. A
     * refused line (out of reach, no number seen) does not stop the others. 400 {@code CHECKS_REQUIRED},
     * {@code TOO_MANY_CHECKS}, {@code DATE_IN_FUTURE}.
     */
    @Transactional
    public ChecksSaved recordChecks(Checks in) {
        require("GV_PLATES", "Embossing checks");
        List<CheckIn> lines = in == null || in.checks() == null ? List.of() : in.checks();
        if (lines.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Give at least one check.", "CHECKS_REQUIRED");
        if (lines.size() > 500) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 500 checks at once.", "TOO_MANY_CHECKS");
        LocalDate on = in.checkedOn() == null ? AppTime.today() : in.checkedOn();
        if (on.isAfter(AppTime.today())) throw new ApiError(HttpStatus.BAD_REQUEST, "Not in the future.", "DATE_IN_FUTURE");
        String by = PublicSectorRules.text(in.checkedBy(), 160, "TEXT_TOO_LONG");
        List<CheckResult> results = new ArrayList<>();
        int saved = 0, mismatched = 0;
        for (CheckIn c : lines) {
            if (c == null || c.assetId() == null) {
                results.add(new CheckResult(null, false, null, "ASSET_REQUIRED", "Choose the asset."));
                continue;
            }
            Map<String, Object> p = new HashMap<>();
            String where = scope(null, null, p);
            p.put("id", c.assetId());
            List<String> registered = cs.sql("SELECT a.attributes ->> 'embossed_number' AS emb FROM asset a WHERE a.id = :id AND a.deleted_at IS NULL" + where)
                    .params(p).list(r -> r.getString(0));
            if (registered.isEmpty()) {
                results.add(new CheckResult(c.assetId(), false, null, "ASSET_NOT_FOUND", "Asset not found"));
                continue;
            }
            EmbossingCheck.Result result;
            try {
                result = PublicSectorRules.result(registered.getFirst(), c.numberSeen(), c.result());
            } catch (ApiError e) {
                results.add(new CheckResult(c.assetId(), false, null, e.getDetails(), e.getMessage()));
                continue;
            }
            EmbossingCheck k = new EmbossingCheck();
            k.setId(JavaUtils.genId());
            k.setOrganisationId(CurrentUser.organisationId());
            k.setAssetId(c.assetId());
            k.setCheckedOn(on);
            k.setNumberSeen(PublicSectorRules.text(c.numberSeen(), 40, "TEXT_TOO_LONG"));
            k.setResult(result);
            k.setCheckedBy(by);
            k.setNote(PublicSectorRules.text(c.note(), 500, "TEXT_TOO_LONG"));
            cs.save(k);
            saved++;
            if (result != EmbossingCheck.Result.MATCH) mismatched++;
            results.add(new CheckResult(c.assetId(), true, result, null, null));
        }
        cs.flush();
        return new ChecksSaved(saved, mismatched, lines.size() - saved, results);
    }

    /** {@code GET /public-sector/embossing-checks?assetId=}: an asset's checks, latest first. */
    public PagedResult<CheckView> checks(UUID assetId, Pageable pageable) {
        require("GV_PLATES", "Embossing checks");
        UUID a = ledger.reachable(assetId).id();
        return Pagination.nativePage(cs.sql("""
                        SELECT k.id AS id, k.asset_id AS asset, k.checked_on AS checked_on, k.number_seen AS seen, k.result AS result, k.checked_by AS by_name,
                               k.note AS note, k.created_by AS created_by
                        FROM ps_embossing_check k WHERE k.asset_id = :asset AND k.deleted_at IS NULL ORDER BY k.checked_on DESC, k.created_at DESC""")
                        .param("asset", a), pageable,
                r -> new CheckView((UUID) r.get(0), (UUID) r.get(1), localDate(r.get(2)), r.getString(3), EmbossingCheck.Result.valueOf(r.getString(4)),
                        r.getString(5), r.getString(6), r.getString(7)));
    }

    // ---- the board of survey

    /** {@code GET /public-sector/board-surveys}: the boards in reach (their branch), latest first. */
    public List<SurveyLine> surveys(BoardSurvey.Status status, UUID branchId) {
        require("BOARD_OF_SURVEY", "Board of survey");
        List<UUID> within = reachIds(branchId);
        return BoardSurvey.query(cs.getEm()).whereIsNull(BoardSurvey._deletedAt).orderByDesc(BoardSurvey._convenedOn).list().stream()
                .filter(s -> within == null || within.contains(s.getBranchId()))
                .filter(s -> status == null || s.getStatus() == status)
                .map(this::line).toList();
    }

    /** {@code GET /public-sector/board-surveys/{id}}: a board and its assets. */
    public SurveyDetail survey(UUID id) {
        require("BOARD_OF_SURVEY", "Board of survey");
        BoardSurvey s = surveyInReach(id);
        return new SurveyDetail(line(s), items(s.getId()));
    }

    /**
     * {@code POST /public-sector/board-surveys}: a board convened for a branch: its title, day, chair and members, and
     * the assets before it (those named, or every asset of the branch and those below it). Numbered BOS-yyyy-nnnnn.
     * 400 {@code TITLE_REQUIRED}, {@code BRANCH_REQUIRED}, {@code CHAIR_REQUIRED}, {@code ASSETS_REQUIRED}, {@code BOARD_TOO_SMALL},
     * {@code TECHNICAL_MEMBER_REQUIRED}, {@code TECHNICAL_MEMBER_NOT_ON_BOARD}, {@code DEPARTMENT_MEMBER_NOT_ON_BOARD}.
     */
    @Transactional
    public SurveyDetail createSurvey(SurveyIn in) {
        require("BOARD_OF_SURVEY", "Board of survey");
        if (in == null || in.branchId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the branch the board surveys.", "BRANCH_REQUIRED");
        UUID branch = branches.getReachable(in.branchId()).getId();
        BoardSurvey s = new BoardSurvey();
        s.setId(JavaUtils.genId());
        s.setOrganisationId(CurrentUser.organisationId());
        LocalDate on = in.convenedOn() == null ? AppTime.today() : in.convenedOn();
        s.setNumber(PublicSectorRules.surveyNumber(on.getYear(), counters.next(CurrentUser.organisationId(), "BOARD_SURVEY-" + on.getYear())));
        s.setTitle(PublicSectorRules.required(in.title(), 200, "TITLE_REQUIRED", "Give the board a title."));
        s.setBranchId(branch);
        s.setConvenedOn(on);
        s.setChair(PublicSectorRules.required(in.chair(), 160, "CHAIR_REQUIRED", "Name the chair of the board."));
        s.setMembers(members(in.members()));
        PublicSectorRules.Makeup makeup = PublicSectorRules.makeup(s.getChair(), s.getMembers(), in.technicalMember(), in.departmentMember());
        s.setTechnicalMember(makeup.technicalMember());
        s.setDepartmentMember(makeup.departmentMember());
        cs.save(s);
        cs.flush();
        List<UUID> assets = Boolean.TRUE.equals(in.allAssets()) ? branchAssets(branch) : in.assetIds() == null ? List.of() : in.assetIds();
        if (assets.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Put at least one asset before the board.", "ASSETS_REQUIRED");
        addItems(s, assets);
        return survey(s.getId());
    }

    /** {@code POST /public-sector/board-surveys/{id}/items}: more assets before an open board. */
    @Transactional
    public SurveyDetail addAssets(UUID id, List<UUID> assetIds) {
        require("BOARD_OF_SURVEY", "Board of survey");
        BoardSurvey s = surveyInReach(id);
        requireOpen(s);
        if (assetIds == null || assetIds.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the assets.", "ASSETS_REQUIRED");
        addItems(s, assetIds);
        return survey(s.getId());
    }

    /**
     * {@code PATCH /public-sector/board-surveys/{id}/items/{itemId}}: the board's finding on an asset, its recommendation
     * (by default what the finding calls for), the condition seen, the cause, the estimated market value and a note. 400
     * {@code RECOMMENDATION_INVALID}, {@code CONDITION_INVALID}, {@code AMOUNT_INVALID}; 409 {@code SURVEY_NOT_OPEN},
     * {@code VERSION_CONFLICT}.
     */
    @Transactional
    public ItemView recordFinding(UUID id, UUID itemId, ItemIn in) {
        require("BOARD_OF_SURVEY", "Board of survey");
        BoardSurvey s = surveyInReach(id);
        requireOpen(s);
        BoardSurveyItem i = itemId == null ? null : BoardSurveyItem.query(cs.getEm()).where(BoardSurveyItem._id, itemId)
                .andWhere(BoardSurveyItem._surveyId, s.getId()).andWhereIsNull(BoardSurveyItem._deletedAt).execute();
        if (i == null) throw new ApiError(HttpStatus.NOT_FOUND, "Not before this board", "ITEM_NOT_FOUND");
        lock(i, in == null ? null : in.version());
        if (in.finding() != null) i.setFinding(in.finding());
        if (in.recommendation() != null) i.setRecommendation(in.recommendation());
        else if (in.finding() != null) i.setRecommendation(PublicSectorRules.defaultFor(in.finding()));
        PublicSectorRules.requireFits(i.getFinding(), i.getRecommendation());
        if (Boolean.TRUE.equals(in.clearConditionSeen())) {
            i.setConditionSeen(null);
        } else if (in.conditionSeen() != null) {
            String c = in.conditionSeen().strip().toUpperCase(Locale.ROOT);
            if (!Set.of("NEW", "GOOD", "FAIR", "POOR", "BROKEN").contains(c)) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "The condition is NEW, GOOD, FAIR, POOR or BROKEN.", "CONDITION_INVALID");
            }
            i.setConditionSeen(c);
        }
        if (in.note() != null) i.setNote(PublicSectorRules.text(in.note(), 1000, "TEXT_TOO_LONG"));
        if (in.cause() != null) i.setCause(in.cause());
        if (in.estimatedValue() != null) i.setEstimatedValue(PublicSectorRules.amount(in.estimatedValue()));
        cs.save(i);
        cs.flush();
        return items(s.getId()).stream().filter(x -> x.id().equals(i.getId())).findFirst().orElseThrow();
    }

    /**
     * {@code POST /public-sector/board-surveys/{id}/submit} {version, summary, members, technicalMember, departmentMember}:
     * the board's make-up checked (members and its technical and department members may be completed here), every asset
     * with its finding, the cause of any asset not serviceable and the estimated value of any for auction. 400
     * {@code FINDINGS_MISSING}, {@code CAUSE_MISSING}, {@code ESTIMATE_MISSING} and the make-up's codes.
     */
    @Transactional
    public SurveyDetail submit(UUID id, SurveyIn in) {
        require("BOARD_OF_SURVEY", "Board of survey");
        BoardSurvey s = surveyInReach(id);
        lock(s, in == null ? null : in.version());
        requireOpen(s);
        if (in != null && in.members() != null) s.setMembers(members(in.members()));
        PublicSectorRules.Makeup makeup = PublicSectorRules.makeup(s.getChair(), s.getMembers(),
                in != null && in.technicalMember() != null ? in.technicalMember() : s.getTechnicalMember(),
                in != null && in.departmentMember() != null ? in.departmentMember() : s.getDepartmentMember());
        s.setTechnicalMember(makeup.technicalMember());
        s.setDepartmentMember(makeup.departmentMember());
        PublicSectorRules.requireSubmittable(items(s.getId()).stream()
                .map(i -> new PublicSectorRules.ItemFacts(i.code() == null ? i.name() : i.code(), i.finding(), i.recommendation(), i.cause(), i.estimatedValue()))
                .toList());
        if (in != null && in.summary() != null) s.setSummary(PublicSectorRules.text(in.summary(), 4000, "TEXT_TOO_LONG"));
        s.setStatus(BoardSurvey.Status.SUBMITTED);
        s.setSubmittedAt(AppTime.now());
        cs.save(s);
        cs.flush();
        return survey(s.getId());
    }

    /**
     * {@code POST /public-sector/board-surveys/{id}/approve} {version}: the head of the entity approves the board's
     * report (not the person who opened it) and the disposals it recommends are raised as drafts, one per method
     * (auction, scrap, write-off of the missing), for the finance team to carry through. 409 {@code SURVEY_NOT_SUBMITTED},
     * {@code SELF_APPROVAL}.
     */
    @Transactional
    public SurveyDetail approve(UUID id, SurveyIn in) {
        require("BOARD_OF_SURVEY", "Board of survey");
        BoardSurvey s = surveyInReach(id);
        lock(s, in == null ? null : in.version());
        if (s.getStatus() != BoardSurvey.Status.SUBMITTED) {
            throw new ApiError(HttpStatus.CONFLICT, "Only a submitted report is approved.", "SURVEY_NOT_SUBMITTED");
        }
        String me = com.pointregister.config.Auditor.current();
        if (me != null && me.equalsIgnoreCase(s.getCreatedBy())) {
            throw new ApiError(HttpStatus.CONFLICT, "Someone other than the person who opened the board approves its report.", "SELF_APPROVAL");
        }
        List<BoardSurveyItem> rows = BoardSurveyItem.query(cs.getEm()).where(BoardSurveyItem._surveyId, s.getId())
                .andWhereIsNull(BoardSurveyItem._deletedAt).list();
        Map<String, List<BoardSurveyItem>> byMethod = new TreeMap<>();
        for (BoardSurveyItem i : rows) {
            String m = PublicSectorRules.disposalMethod(i.getRecommendation());
            if (m != null) byMethod.computeIfAbsent(m, k -> new ArrayList<>()).add(i);
        }
        for (Map.Entry<String, List<BoardSurveyItem>> e : byMethod.entrySet()) {
            // an auction's reserve price: the board's estimated market values
            // (none when the board gave no estimate: the disposal then asks for one before it is submitted)
            BigDecimal reserve = "AUCTION".equals(e.getKey()) ? e.getValue().stream().map(BoardSurveyItem::getEstimatedValue).map(PublicSectorService::nz)
                    .reduce(BigDecimal.ZERO, BigDecimal::add) : null;
            if (reserve != null && reserve.signum() == 0) reserve = null;
            // the board found assets missing: a loss, written off with Parliament's approval (PFM Act s.52)
            List<String> steps = "WRITE_OFF".equals(e.getKey()) && e.getValue().stream().anyMatch(i -> i.getFinding() == BoardSurveyItem.Finding.MISSING)
                    ? List.of("PARLIAMENT") : null;
            DisposalService.DisposalView d = disposals.create(new DisposalService.NewDisposal(e.getValue().stream().map(BoardSurveyItem::getAssetId).toList(),
                    Disposal.SourceType.ASSET, null, Disposal.Method.valueOf(e.getKey()),
                    "Board of survey " + s.getNumber() + ": " + label(e.getKey()).toLowerCase(Locale.ROOT) + " as the board recommends", reserve,
                    financeSettings.settings().currency(), steps, List.of(), reserve));
            for (BoardSurveyItem i : e.getValue()) {
                i.setDisposalId(d.id());
                cs.save(i);
            }
        }
        s.setStatus(BoardSurvey.Status.APPROVED);
        s.setApprovedAt(AppTime.now());
        s.setApprovedByMembershipId(CurrentUser.membershipId());
        cs.save(s);
        cs.flush();
        return survey(s.getId());
    }

    /** {@code GET /public-sector/board-surveys/{id}/report}: the board's report (PDF or Excel) with lines for the chair and members. */
    public Document surveyReport(UUID id, ReportWriter.Format format) {
        require("BOARD_OF_SURVEY", "Board of survey");
        BoardSurvey s = surveyInReach(id);
        SurveyLine l = line(s);
        List<ReportDocument.Fact> facts = new ArrayList<>(List.of(new ReportDocument.Fact("Board", s.getNumber()), new ReportDocument.Fact("Title", s.getTitle()),
                new ReportDocument.Fact("Branch", l.branchName()), new ReportDocument.Fact("Convened", DAY.format(s.getConvenedOn())),
                new ReportDocument.Fact("Chair", s.getChair()), new ReportDocument.Fact("Members", String.join(", ", s.getMembers())),
                new ReportDocument.Fact("Status", label(s.getStatus().name())), new ReportDocument.Fact("Assets", String.valueOf(l.assets()))));
        if (s.getApprovedAt() != null) facts.add(new ReportDocument.Fact("Approved", DAY.format(s.getApprovedAt().atZoneSameInstant(AppTime.ZONE))));
        if (s.getTechnicalMember() != null) facts.add(new ReportDocument.Fact("Technical member", s.getTechnicalMember()));
        if (s.getDepartmentMember() != null) facts.add(new ReportDocument.Fact("Member from the department", s.getDepartmentMember()));
        if (s.getSummary() != null) facts.add(new ReportDocument.Fact("Summary", s.getSummary()));
        facts.add(new ReportDocument.Fact("Copies to", "The store; Supply and Stores Inspectorate; Auditor-General; Ministry of Finance; "
                + "Controller and Accountant-General"));
        // the parts of Form SMM10: fair wear and tear apart from other causes, the serviceable last
        Map<String, ReportDocument.TableBuilder> parts = new LinkedHashMap<>();
        for (String part : List.of("Fair wear and tear", "Other causes (accident, theft or loss, negligence)", "Serviceable")) {
            parts.put(part, new ReportDocument.TableBuilder(part, ReportLayouts.PS_SURVEY_ITEMS));
        }
        for (ItemView i : items(s.getId())) {
            parts.get(PublicSectorRules.reportPart(i.finding(), i.cause())).row(i.code(), i.name(), i.embossedNumber(), i.location(),
                    i.acquiredOn() == null ? "" : DAY.format(i.acquiredOn()), i.cost(), i.nbv(), i.estimatedValue(), label(i.conditionSeen()),
                    label(i.finding() == null ? null : i.finding().name()) + (i.cause() == null ? "" : " (" + label(i.cause().name()).toLowerCase(Locale.ROOT) + ")"),
                    label(i.recommendation() == null ? null : i.recommendation().name()) + (i.disposalNumber() == null ? "" : " (" + i.disposalNumber() + ")"),
                    i.note());
        }
        List<String> signatures = new ArrayList<>(List.of("Chair: " + s.getChair()));
        s.getMembers().stream().filter(m -> !m.equals(s.getChair())).forEach(m -> signatures.add("Member: " + m
                + (m.equals(s.getTechnicalMember()) ? " (technical)" : "") + (m.equals(s.getDepartmentMember()) ? " (department)" : "")));
        signatures.add("Approved: head of entity");
        ReportDocument doc = new ReportDocument("Board of survey report (Form SMM10)", organisations.current().getName(), facts,
                parts.values().stream().map(ReportDocument.TableBuilder::build).toList(), null, null, false, signatures);
        return document(s.getNumber(), doc, format);
    }

    // ---- the Auditor-General's audit pack

    /**
     * {@code GET /public-sector/audit-pack?year=}: the pack the Auditor-General's team asks for at the year's audit: the
     * register by PFM class; the year's additions, disposals and moves between branches; the exceptions (assets missing,
     * embossing not matching or not checked, GV vehicles out of order); and the boards of survey of the year. PDF or Excel.
     */
    public Document auditPack(Integer yearIn, UUID branchId, String sector, ReportWriter.Format format) {
        require("AUDIT_PACK", "Audit pack");
        int year = yearIn == null ? AppTime.today().getYear() - 1 : yearIn;
        if (year < 2000 || year > AppTime.today().getYear()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose a year up to this one.", "YEAR_INVALID");
        LocalDate from = LocalDate.of(year, 1, 1);
        LocalDate to = LocalDate.of(year, 12, 31);
        List<RegisterLine> register = registerLines(branchId, sector, null);
        List<RegisterLine> atYearEnd = registerAt(to, branchId, sector);
        List<ReportDocument.Table> tables = new ArrayList<>();
        tables.add(summaryTable("Register by PFM class at " + DAY.format(to), classTotals(atYearEnd)));
        // additions: acquired in the year
        ReportDocument.TableBuilder add = new ReportDocument.TableBuilder("Additions in " + year, ReportLayouts.PS_AUDIT_ADDITIONS);
        BigDecimal added = BigDecimal.ZERO;
        int additions = 0;
        for (RegisterLine l : register) {
            if (l.acquiredOn() == null || l.acquiredOn().isBefore(from) || l.acquiredOn().isAfter(to)) continue;
            add.row(l.code(), l.name(), l.pfmClass(), l.branchName(), DAY.format(l.acquiredOn()), l.fundingSource(), l.cost());
            added = added.add(nz(l.cost()));
            additions++;
        }
        tables.add(add.build());
        Map<String, Object> p = new HashMap<>();
        String where = scope(branchId, sector, p);
        p.put("from", from);
        p.put("to", to);
        ReportDocument.TableBuilder dis = new ReportDocument.TableBuilder("Disposals in " + year, ReportLayouts.PS_AUDIT_DISPOSALS);
        cs.sql("""
                        SELECT d.number AS number, d.disposal_date AS on_date, a.code AS code, a.name AS name, d.method AS method, d.actual_proceeds AS proceeds,
                               d.status AS status
                        FROM disposal d JOIN disposal_item i ON i.disposal_id = d.id JOIN asset a ON a.id = i.asset_id
                        WHERE d.deleted_at IS NULL AND COALESCE(d.disposal_date, CAST(d.created_at AS date)) BETWEEN :from AND :to""" + where
                        + " ORDER BY d.number, a.code LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> {
                    LocalDate on = localDate(r.get(1));
                    dis.row(r.getString(0), on == null ? "" : DAY.format(on), r.getString(2), r.getString(3), label(r.getString(4)), r.get(5), label(r.getString(6)));
                    return null;
                });
        tables.add(dis.build());
        ReportDocument.TableBuilder mv = new ReportDocument.TableBuilder("Moves between branches in " + year, ReportLayouts.PS_AUDIT_MOVEMENTS);
        cs.sql("""
                        SELECT m.number AS number, m.dispatched_at AS sent, fb.name AS from_name, tb.name AS to_name, m.received_at AS got, count(*) AS n, m.status AS status
                        FROM movement m JOIN movement_item mi ON mi.movement_id = m.id JOIN asset a ON a.id = mi.asset_id
                        JOIN branch fb ON fb.id = m.from_branch_id LEFT JOIN branch tb ON tb.id = m.to_branch_id
                        WHERE m.deleted_at IS NULL AND m.type = 'BRANCH_TO_BRANCH' AND CAST(m.created_at AS date) BETWEEN :from AND :to""" + where
                        + " GROUP BY m.id, m.number, m.dispatched_at, fb.name, tb.name, m.received_at, m.status ORDER BY m.number LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> {
                    OffsetDateTime sent = offset(r.get(1));
                    OffsetDateTime got = offset(r.get(4));
                    mv.row(r.getString(0), sent == null ? "" : DAY.format(sent.atZoneSameInstant(AppTime.ZONE)), r.getString(2), r.getString(3),
                            got == null ? "" : DAY.format(got.atZoneSameInstant(AppTime.ZONE)), r.get(5), label(r.getString(6)));
                    return null;
                });
        tables.add(mv.build());
        // exceptions: missing, embossing, vehicles
        ReportDocument.TableBuilder ex = new ReportDocument.TableBuilder("Exceptions (as they stand now)", ReportLayouts.PS_AUDIT_EXCEPTIONS);
        int exceptions = 0;
        for (RegisterLine l : register) {
            if ("MISSING".equals(l.status())) {
                ex.row(l.code(), l.name(), l.branchName(), "Missing from its place", "");
                exceptions++;
            }
        }
        Embossing emb = embossing(branchId, sector, null, null, org.springframework.data.domain.PageRequest.of(0, MAX_ROWS));
        for (EmbossingLine l : emb.page().pageResult()) {
            String issue = switch (l.state()) {
                case MISMATCH -> "Embossed number does not match (seen " + Objects.toString(l.lastNumberSeen(), "") + ")";
                case ILLEGIBLE -> "Embossed number illegible";
                case MISSING -> "Embossed number missing";
                case NEVER_CHECKED -> "Embossing never checked";
                case DUE -> "Embossing check over 12 months old";
                default -> null;
            };
            if (issue == null) continue;
            ex.row(l.code(), l.name(), l.branchName(), issue, l.lastCheckedOn() == null ? "" : DAY.format(l.lastCheckedOn()));
            exceptions++;
        }
        for (Vehicle v : vehicles(branchId, sector, null).items()) {
            for (PublicSectorRules.VehicleFlag f : v.flags()) {
                ex.row(v.code(), v.name() + (v.gvPlate() == null ? "" : " (" + v.gvPlate() + ")"), v.branchName(), label(f.name()), "");
                exceptions++;
            }
        }
        tables.add(ex.build());
        ReportDocument.TableBuilder bs = new ReportDocument.TableBuilder("Boards of survey in " + year, ReportLayouts.PS_AUDIT_SURVEYS);
        List<UUID> within = reachIds(branchId);
        for (BoardSurvey s : BoardSurvey.query(cs.getEm()).whereIsNull(BoardSurvey._deletedAt).orderByAsc(BoardSurvey._convenedOn).list()) {
            if (s.getConvenedOn().isBefore(from) || s.getConvenedOn().isAfter(to) || (within != null && !within.contains(s.getBranchId()))) continue;
            SurveyLine l = line(s);
            Map<String, Integer> r = l.recommendations();
            bs.row(s.getNumber(), DAY.format(s.getConvenedOn()), l.branchName(), label(s.getStatus().name()), l.assets(), r.getOrDefault("KEEP", 0),
                    r.getOrDefault("REPAIR", 0), r.getOrDefault("DISPOSE_AUCTION", 0) + r.getOrDefault("DISPOSE_SCRAP", 0), r.getOrDefault("WRITE_OFF", 0),
                    s.getApprovedAt() == null ? "" : DAY.format(s.getApprovedAt().atZoneSameInstant(AppTime.ZONE)));
        }
        tables.add(bs.build());
        List<ReportDocument.Fact> facts = List.of(new ReportDocument.Fact("Financial year", String.valueOf(year)), scopeFact(branchId),
                new ReportDocument.Fact("Assets at " + DAY.format(to), String.valueOf(atYearEnd.size())),
                new ReportDocument.Fact("Cost at " + DAY.format(to), money(sum(atYearEnd, RegisterLine::cost))),
                new ReportDocument.Fact("Net book value at " + DAY.format(to), money(sum(atYearEnd, RegisterLine::nbv))),
                new ReportDocument.Fact("Assets on the register now", String.valueOf(register.size())),
                new ReportDocument.Fact("Additions", additions + " (" + money(added) + ")"),
                new ReportDocument.Fact("Exceptions", String.valueOf(exceptions)));
        ReportDocument doc = new ReportDocument("Audit pack for the Auditor-General, " + year, organisations.current().getName(), facts, tables);
        return document("audit-pack-" + year, doc, format);
    }

    /**
     * The register as it stood at the end of a day: the assets acquired by then and not yet disposed of (no disposal
     * carried out by that day), with their book's cost and the depreciation charged in posted runs up to that month (the
     * book's accumulated less what posted runs charged after it).
     */
    private List<RegisterLine> registerAt(LocalDate day, UUID branchId, String sector) {
        Map<String, Object> p = new HashMap<>();
        String where = scope(branchId, sector, p).replace(" AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')", "");
        p.put("day", day);
        p.put("year", day.getYear());
        p.put("month", day.getMonthValue());
        return cs.sql("""
                        SELECT a.id AS id, a.code AS code, a.name AS name, a.attributes ->> 'pfm_class' AS cls, a.branch_id AS branch, b.name AS branch_name,
                               a.acquisition_date AS acquired, a.attributes ->> 'funding_source' AS funding,
                               COALESCE(bk.cost, a.acquisition_cost, 0) AS cost,
                               GREATEST(COALESCE(bk.accumulated, 0) - COALESCE((SELECT sum(dl.amount) FROM depreciation_line dl
                                    JOIN depreciation_run r ON r.id = dl.run_id JOIN book bb ON bb.id = r.book_id
                                    WHERE dl.asset_id = a.id AND bb.type = 'ACCOUNTING' AND r.status = 'POSTED' AND r.deleted_at IS NULL
                                      AND (r.year > :year OR (r.year = :year AND r.month > :month))), 0), 0) AS dep
                        FROM asset a JOIN branch b ON b.id = a.branch_id
                        LEFT JOIN LATERAL\s""" + BOOK + """
                 bk ON true
                        WHERE a.deleted_at IS NULL AND (a.acquisition_date IS NULL OR a.acquisition_date <= :day)
                          AND a.status <> 'TRANSFERRED_OUT'
                          AND NOT EXISTS (SELECT 1 FROM disposal d JOIN disposal_item di ON di.disposal_id = d.id
                                          WHERE di.asset_id = a.id AND d.deleted_at IS NULL AND d.status = 'EXECUTED'
                                            AND COALESCE(d.disposal_date, CAST(d.executed_at AS date)) <= :day)""" + where
                        + " ORDER BY a.code LIMIT " + MAX_ROWS)
                .params(p)
                .list(r -> {
                    BigDecimal cost = (BigDecimal) r.get(8);
                    BigDecimal dep = (BigDecimal) r.get(9);
                    return new RegisterLine((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), null, (UUID) r.get(4), r.getString(5), null,
                            localDate(r.get(6)), r.getString(7), cost, dep, nz(cost).subtract(nz(dep)), null, null, null, null, null, null, null);
                });
    }

    // ---- helpers

    private void addItems(BoardSurvey s, List<UUID> assetIds) {
        Set<UUID> already = new HashSet<>();
        BoardSurveyItem.query(cs.getEm()).where(BoardSurveyItem._surveyId, s.getId()).andWhereIsNull(BoardSurveyItem._deletedAt).list()
                .forEach(i -> already.add(i.getAssetId()));
        for (UUID a : new LinkedHashSet<>(assetIds)) {
            if (a == null || already.contains(a)) continue;
            AssetLedger.AssetRef ref = ledger.reachable(a);
            BoardSurveyItem i = new BoardSurveyItem();
            i.setId(JavaUtils.genId());
            i.setOrganisationId(CurrentUser.organisationId());
            i.setSurveyId(s.getId());
            i.setAssetId(ref.id());
            cs.save(i);
        }
        cs.flush();
    }

    /** The assets of the branch and those below it, on the register and in reach. */
    private List<UUID> branchAssets(UUID branch) {
        Map<String, Object> p = new HashMap<>();
        String where = scope(branch, null, p).replace("a.sector_code = 'PUBLIC_SECTOR'", "true");
        return cs.sql("SELECT a.id FROM asset a WHERE a.deleted_at IS NULL AND a.status NOT IN ('DISPOSED', 'TRANSFERRED_OUT')" + where
                + " ORDER BY a.code LIMIT " + MAX_ROWS).params(p).list(r -> (UUID) r.get(0));
    }

    private List<ItemView> items(UUID survey) {
        return cs.sql("""
                        SELECT i.id AS id, i.asset_id AS asset, a.code AS code, a.name AS name, a.attributes ->> 'embossed_number' AS emb, i.finding AS finding,
                               i.recommendation AS rec, i.condition_seen AS cond, i.note AS note, i.disposal_id AS disposal, d.number AS disposal_number,
                               i.version AS version, i.cause AS cause, i.estimated_value AS estimate,
                               CASE WHEN l.name IS NULL THEN b.name ELSE b.name || ', ' || l.name END AS place, a.acquisition_date AS acquired,
                               COALESCE(bk.cost, a.acquisition_cost) AS cost, COALESCE(bk.nbv, a.acquisition_cost) AS nbv
                        FROM ps_board_survey_item i JOIN asset a ON a.id = i.asset_id LEFT JOIN disposal d ON d.id = i.disposal_id
                        JOIN branch b ON b.id = a.branch_id LEFT JOIN location l ON l.id = a.location_id
                        LEFT JOIN LATERAL\s""" + BOOK + """
                 bk ON true
                        WHERE i.survey_id = :survey AND i.deleted_at IS NULL ORDER BY a.code""")
                .param("survey", survey)
                .list(r -> new ItemView((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(3), r.getString(4),
                        r.get(5) == null ? null : BoardSurveyItem.Finding.valueOf(r.getString(5)),
                        r.get(6) == null ? null : BoardSurveyItem.Recommendation.valueOf(r.getString(6)), r.getString(7), r.getString(8), (UUID) r.get(9),
                        r.getString(10), ((Number) r.get(11)).longValue(), r.get(12) == null ? null : BoardSurveyItem.Cause.valueOf(r.getString(12)),
                        (BigDecimal) r.get(13), r.getString(14), localDate(r.get(15)), (BigDecimal) r.get(16), (BigDecimal) r.get(17)));
    }

    private SurveyLine line(BoardSurvey s) {
        String branchName = cs.sql("SELECT name FROM branch WHERE id = :id").param("id", s.getBranchId()).scalar(String.class);
        Map<String, Integer> recs = new TreeMap<>();
        int[] n = new int[2];
        BoardSurveyItem.query(cs.getEm()).where(BoardSurveyItem._surveyId, s.getId()).andWhereIsNull(BoardSurveyItem._deletedAt).list().forEach(i -> {
            n[0]++;
            if (i.getFinding() != null) n[1]++;
            if (i.getRecommendation() != null) recs.merge(i.getRecommendation().name(), 1, Integer::sum);
        });
        return new SurveyLine(s.getId(), s.getNumber(), s.getTitle(), s.getBranchId(), branchName, s.getConvenedOn(), s.getChair(), List.copyOf(s.getMembers()),
                s.getStatus(), n[0], n[1], recs, s.getSubmittedAt(), s.getApprovedAt(), s.getSummary(), s.getCreatedBy(), s.getVersion(),
                s.getTechnicalMember(), s.getDepartmentMember());
    }

    private BoardSurvey surveyInReach(UUID id) {
        BoardSurvey s = id == null ? null : BoardSurvey.query(cs.getEm()).where(BoardSurvey._id, id).andWhereIsNull(BoardSurvey._deletedAt).execute();
        List<UUID> within = reachIds(null);
        if (s == null || (within != null && !within.contains(s.getBranchId()))) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Board of survey not found", "SURVEY_NOT_FOUND");
        }
        return s;
    }

    private static void requireOpen(BoardSurvey s) {
        if (s.getStatus() != BoardSurvey.Status.OPEN) throw new ApiError(HttpStatus.CONFLICT, "This board's report is submitted.", "SURVEY_NOT_OPEN");
    }

    private static List<String> members(List<String> in) {
        if (in == null) return new ArrayList<>();
        List<String> out = new ArrayList<>();
        for (String m : in) {
            String v = PublicSectorRules.text(m, 160, "TEXT_TOO_LONG");
            if (v != null && !out.contains(v)) out.add(v);
        }
        if (out.size() > 12) throw new ApiError(HttpStatus.BAD_REQUEST, "At most 12 members.", "TOO_MANY_MEMBERS");
        return out;
    }

    private void lock(com.pointregister.entities.BaseModel row, Long version) {
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        cs.getEm().refresh(row, LockModeType.PESSIMISTIC_WRITE);
        if (version != row.getVersion()) throw new ApiError(HttpStatus.CONFLICT, "Changed by someone else. Reload it.", "VERSION_CONFLICT");
    }

    private void require(String feature, String name) {
        if (!features.enabled(feature)) {
            throw new ApiError(HttpStatus.NOT_FOUND, "This is not part of this organisation's sectors (" + name + ").", "FEATURE_NOT_ENABLED");
        }
    }

    private ReportDocument.Fact scopeFact(UUID branchId) {
        return new ReportDocument.Fact("Scope", branchId == null ? "All branches in reach" : branches.getReachable(branchId).getName());
    }

    private static Document document(String name, ReportDocument doc, ReportWriter.Format format) {
        ReportWriter.Format f = format == null ? ReportWriter.Format.PDF : format;
        return new Document(name + "." + f.extension, f.contentType, ReportWriter.write(doc, f));
    }

    private List<UUID> reachIds(UUID branchId) {
        BranchScope reach = access.scope();
        List<UUID> within = reach.all() ? null : branches.reachableIds(reach);
        if (branchId == null) return within;
        String path = branches.getReachable(branchId).getPath();
        List<UUID> subtree = cs.sql("SELECT id FROM branch WHERE organisation_id = :org AND path <@ CAST(:path AS ltree)")
                .param("org", CurrentUser.organisationId()).param("path", path).list(r -> (UUID) r.get(0));
        return within == null ? subtree : subtree.stream().filter(within::contains).toList();
    }

    /** The asset filter (on {@code a}): the PUBLIC_SECTOR sector, the branches in reach (narrowed to a branch), the sector reach and switcher. */
    private String scope(UUID branchId, String sector, Map<String, Object> p) {
        StringBuilder w = new StringBuilder(" AND a.sector_code = 'PUBLIC_SECTOR'");
        List<UUID> within = reachIds(branchId);
        if (within != null) {
            if (within.isEmpty()) return w.append(" AND false").toString();
            w.append(" AND a.branch_id IN (:branches)");
            p.put("branches", within);
        }
        var sectors = access.sectorScope();
        if (!sectors.all()) {
            if (sectors.codes().isEmpty()) return w.append(" AND false").toString();
            w.append(" AND a.sector_code IN (:reachSectors)");
            p.put("reachSectors", List.copyOf(sectors.codes()));
        }
        if (sector != null && !sector.isBlank()) {
            String code = sector.strip().toUpperCase(Locale.ROOT);
            access.requireSector(code);
            w.append(" AND a.sector_code = :sector");
            p.put("sector", code);
        }
        return w.toString();
    }

    private static <T> BigDecimal sum(List<T> rows, java.util.function.Function<T, BigDecimal> f) {
        return rows.stream().map(f).map(PublicSectorService::nz).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static BigDecimal nz(BigDecimal v) {
        return v == null ? BigDecimal.ZERO : v;
    }

    private static String money(BigDecimal v) {
        return "GHS " + String.format(Locale.ENGLISH, "%,.2f", nz(v));
    }

    private static String label(String code) {
        if (code == null || code.isBlank()) return "";
        String s = code.replace('_', ' ').toLowerCase(Locale.ROOT);
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    static LocalDate localDate(Object v) {
        return switch (v) {
            case null -> null;
            case LocalDate d -> d;
            case java.sql.Date d -> d.toLocalDate();
            default -> LocalDate.parse(v.toString().substring(0, 10));
        };
    }

    static OffsetDateTime offset(Object v) {
        return switch (v) {
            case null -> null;
            case OffsetDateTime o -> o;
            case java.time.Instant i -> i.atOffset(java.time.ZoneOffset.UTC);
            case java.sql.Timestamp t -> t.toInstant().atOffset(java.time.ZoneOffset.UTC);
            case java.time.ZonedDateTime z -> z.toOffsetDateTime();
            default -> OffsetDateTime.parse(v.toString());
        };
    }
}
