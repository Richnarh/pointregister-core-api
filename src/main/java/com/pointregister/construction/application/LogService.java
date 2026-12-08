package com.pointregister.construction.application;

import com.pointregister.asset.application.AssetLedger;
import com.pointregister.construction.domain.PlantHire;
import com.pointregister.construction.domain.PlantLog;
import com.pointregister.construction.domain.Project;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Daily plant logs (PLANT_LOGS): each day of an asset or a hired machine, its hours worked, idle and broken down, the
 * operator, meter reading and fuel, booked to a project (the one it is allocated or hired to by default); utilisation
 * by asset, project or category over a period (worked hours of the hours logged, and available hours: worked and
 * idle); and a project's plant register and cost: what was allocated and hired to it in a period with their days and
 * cost, against its plant budget, with its logged hours.
 */
@Service
@Transactional(readOnly = true)
public class LogService {
    static final String FEATURE = "PLANT_LOGS";
    private static final BigDecimal MAX_METER = new BigDecimal("100000000");
    private static final BigDecimal MAX_FUEL = new BigDecimal("10000000");
    private static final Set<String> CLEARABLE = Set.of("projectId", "operatorName", "meterReading", "fuelLitres", "note");

    private final CrudService cs;
    private final ConScope scope;
    private final AssetLedger ledger;
    private final ProjectService projects;
    private final HireService hires;

    public LogService(CrudService cs, ConScope scope, AssetLedger ledger, ProjectService projects, HireService hires) {
        this.cs = cs;
        this.scope = scope;
        this.ledger = ledger;
        this.projects = projects;
        this.hires = hires;
    }

    /** One of {@code assetId} (the register's) or {@code hireId} (a hired machine). */
    public record LogView(UUID id, LocalDate logDate, UUID assetId, String assetCode, UUID hireId, String hireNumber, String machine, UUID branchId,
                          String branchName, UUID projectId, String projectCode, BigDecimal workedHours, BigDecimal idleHours, BigDecimal downHours,
                          String operatorName, BigDecimal meterReading, BigDecimal fuelLitres, String note, long version) {
    }

    public record LogList(BigDecimal worked, BigDecimal idle, BigDecimal down, boolean truncated, PagedResult<LogView> logs) {
    }

    /** A machine's day: {@code projectId} defaults to the project it is allocated or hired to. */
    public record LogItem(UUID assetId, UUID hireId, UUID projectId, BigDecimal workedHours, BigDecimal idleHours, BigDecimal downHours,
                          String operatorName, BigDecimal meterReading, BigDecimal fuelLitres, String note) {
    }

    /** A site's daily sheet: the machines' day. */
    public record LogsIn(LocalDate logDate, List<LogItem> items) {
    }

    public record LogChangeIn(Long version, UUID projectId, BigDecimal workedHours, BigDecimal idleHours, BigDecimal downHours, String operatorName,
                              BigDecimal meterReading, BigDecimal fuelLitres, String note, List<String> clear) {
    }

    public enum GroupBy { ASSET, PROJECT, CATEGORY }

    /**
     * {@code kind}: what {@code id} is: ASSET (an own machine), HIRE (hired-in plant), PROJECT or CATEGORY; none on the
     * total, nor on "No project" or the hired plant's category line. {@code utilisation}: worked of the hours logged (%);
     * {@code availability}: worked and idle of the hours logged (%).
     */
    public record UtilisationLine(UUID id, String kind, String label, int days, BigDecimal worked, BigDecimal idle, BigDecimal down, BigDecimal utilisation,
                                  BigDecimal availability) {
    }

    public record Utilisation(LocalDate from, LocalDate to, GroupBy groupBy, UtilisationLine total, List<UtilisationLine> lines) {
    }

    /**
     * A project's plant in a period: what was allocated ({@code days} and {@code cost} in the period) and hired to it,
     * the cost by currency, the budget and what is left of it (in the project's currency), and its logged hours.
     */
    public record ProjectRegister(ProjectService.ProjectView project, LocalDate from, LocalDate to, OffsetDateTime generatedAt,
                                  List<ProjectService.AllocationView> allocations, List<HireService.HireView> hires, Map<String, BigDecimal> cost,
                                  BigDecimal budget, BigDecimal remaining, UtilisationLine hours) {
    }

    // ---- logs

    /**
     * {@code GET /construction/plant-logs}: newest first; by period, asset, hire, project and the switchers (on the
     * asset, or the hire's site); with the hours of all of them.
     */
    public LogList list(LocalDate from, LocalDate to, UUID assetId, UUID hireId, UUID projectId, UUID branchId, String sector, Pageable pageable) {
        scope.require(FEATURE, "Plant logs");
        ConRules.period(from, to);
        if (assetId != null) ledger.reachable(assetId);
        if (hireId != null) hires.entity(hireId);
        if (projectId != null) projects.entity(projectId);
        List<LogView> all = rows(new Filter(null, from, to, assetId, hireId, projectId, branchId, sector));
        BigDecimal w = BigDecimal.ZERO.setScale(1), i = BigDecimal.ZERO.setScale(1), d = BigDecimal.ZERO.setScale(1);
        for (LogView l : all) {
            w = w.add(l.workedHours());
            i = i.add(l.idleHours());
            d = d.add(l.downHours());
        }
        return new LogList(w, i, d, all.size() >= ProjectService.MAX_ROWS, Pagination.page(all, pageable));
    }

    /** {@code GET /construction/plant-logs/{id}}. 404 {@code LOG_NOT_FOUND}. */
    public LogView get(UUID id) {
        scope.require(FEATURE, "Plant logs");
        return rows(new Filter(List.of(entity(id).getId()), null, null, null, null, null, null, null)).getFirst();
    }

    /**
     * {@code POST /construction/plant-logs}: a day's sheet, each machine once. 400 {@code DATES_REQUIRED},
     * {@code DATE_IN_FUTURE}, {@code ITEMS_REQUIRED}, {@code TOO_MANY_ITEMS}, {@code MACHINE_REQUIRED},
     * {@code HOURS_INVALID}, {@code READING_INVALID}, {@code DATE_INVALID}, {@code TEXT_TOO_LONG}; 404
     * {@code ASSET_NOT_FOUND}, {@code HIRE_NOT_FOUND}, {@code PROJECT_NOT_FOUND}; 409 {@code ASSET_NOT_AVAILABLE},
     * {@code LOG_EXISTS}, {@code REPEATED_MACHINE}.
     */
    @Transactional
    public List<LogView> create(LogsIn in) {
        scope.require(FEATURE, "Plant logs");
        if (in == null || in.logDate() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the day.", "DATES_REQUIRED");
        LocalDate day = ConRules.notFuture(in.logDate(), AppTime.today(), "The day logged");
        List<LogItem> items = in.items() == null ? List.of() : in.items().stream().filter(Objects::nonNull).toList();
        if (items.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Log at least one machine.", "ITEMS_REQUIRED");
        if (items.size() > ConRules.MAX_LOGS) throw new ApiError(HttpStatus.BAD_REQUEST, "Log at most " + ConRules.MAX_LOGS + " at once.", "TOO_MANY_ITEMS");
        Set<UUID> seen = new HashSet<>();
        List<UUID> made = new ArrayList<>();
        for (LogItem i : items) {
            if ((i.assetId() == null) == (i.hireId() == null)) {
                throw new ApiError(HttpStatus.BAD_REQUEST, "Each line is of one asset or one hired machine.", "MACHINE_REQUIRED");
            }
            if (!seen.add(i.assetId() != null ? i.assetId() : i.hireId())) {
                throw new ApiError(HttpStatus.CONFLICT, "A machine is on the sheet twice.", "REPEATED_MACHINE");
            }
            made.add(logOne(day, i).getId());
        }
        cs.flush();
        return rows(new Filter(made, null, null, null, null, null, null, null));
    }

    /**
     * {@code PATCH /construction/plant-logs/{id}}: a correction; {@code clear} empties projectId, operatorName,
     * meterReading, fuelLitres or note. 400 {@code VERSION_REQUIRED}, {@code CLEAR_NOT_ALLOWED}, {@code HOURS_INVALID},
     * {@code READING_INVALID}; 404 {@code LOG_NOT_FOUND}, {@code PROJECT_NOT_FOUND}; 409 {@code VERSION_CONFLICT}.
     */
    @Transactional
    public LogView change(UUID id, LogChangeIn in) {
        scope.require(FEATURE, "Plant logs");
        PlantLog l = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        List<String> clear = in.clear() == null ? List.of() : in.clear();
        for (String c : clear) if (!CLEARABLE.contains(c)) throw new ApiError(HttpStatus.BAD_REQUEST, c + " cannot be cleared.", "CLEAR_NOT_ALLOWED");
        Project project = in.projectId() == null ? null : projects.entity(in.projectId());
        lock(l, in.version());
        BigDecimal w = in.workedHours() != null ? ConRules.hours(in.workedHours()) : l.getWorkedHours();
        BigDecimal i = in.idleHours() != null ? ConRules.hours(in.idleHours()) : l.getIdleHours();
        BigDecimal d = in.downHours() != null ? ConRules.hours(in.downHours()) : l.getDownHours();
        ConRules.dayHours(w, i, d);
        l.setWorkedHours(w);
        l.setIdleHours(i);
        l.setDownHours(d);
        if (project != null) l.setProjectId(project.getId());
        if (in.operatorName() != null) l.setOperatorName(ConRules.text(in.operatorName(), 120));
        if (in.meterReading() != null) l.setMeterReading(ConRules.reading(in.meterReading(), MAX_METER));
        if (in.fuelLitres() != null) l.setFuelLitres(ConRules.reading(in.fuelLitres(), MAX_FUEL));
        if (in.note() != null) l.setNote(ConRules.text(in.note(), 500));
        if (clear.contains("projectId")) l.setProjectId(null);
        if (clear.contains("operatorName")) l.setOperatorName(null);
        if (clear.contains("meterReading")) l.setMeterReading(null);
        if (clear.contains("fuelLitres")) l.setFuelLitres(null);
        if (clear.contains("note")) l.setNote(null);
        cs.save(l);
        cs.flush();
        return rows(new Filter(List.of(l.getId()), null, null, null, null, null, null, null)).getFirst();
    }

    /** {@code DELETE /construction/plant-logs/{id}?version=}: a day logged by mistake. 409 {@code VERSION_CONFLICT}. */
    @Transactional
    public void delete(UUID id, Long version) {
        scope.require(FEATURE, "Plant logs");
        PlantLog l = entity(id);
        if (version == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        lock(l, version);
        l.setDeletedAt(AppTime.now());
        cs.save(l);
        cs.flush();
    }

    // ---- utilisation and the project's register

    /**
     * {@code GET /construction/utilisation?from=&to=&groupBy=ASSET|PROJECT|CATEGORY&projectId=&branchId=&sector=}: the
     * last 30 days by default, at most 366 days; busiest first.
     */
    public Utilisation utilisation(LocalDate from, LocalDate to, GroupBy groupBy, UUID projectId, UUID branchId, String sector) {
        scope.require(FEATURE, "Plant logs");
        LocalDate today = AppTime.today();
        LocalDate t = to != null ? to : today;
        LocalDate f = from != null ? from : t.minusDays(29);
        ConRules.period(f, t);
        if (ChronoUnit.DAYS.between(f, t) > 365) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose a period of a year at most.", "PERIOD_INVALID");
        if (projectId != null) projects.entity(projectId);
        GroupBy by = groupBy == null ? GroupBy.ASSET : groupBy;
        List<LogView> logs = rows(new Filter(null, f, t, null, null, projectId, branchId, sector));
        Map<UUID, String> categoryOf = new HashMap<>();
        Map<UUID, UUID> categoryIdOf = new HashMap<>();
        if (by == GroupBy.CATEGORY) {
            List<UUID> assets = logs.stream().map(LogView::assetId).filter(Objects::nonNull).distinct().toList();
            if (!assets.isEmpty()) {
                cs.sql("SELECT a.id, c.id, c.name FROM asset a JOIN asset_category c ON c.id = a.category_id WHERE a.id IN (:ids)").param("ids", assets)
                        .list(r -> {
                            categoryIdOf.put((UUID) r.get(0), (UUID) r.get(1));
                            return categoryOf.put((UUID) r.get(0), r.getString(2));
                        });
            }
        }
        record Acc(UUID id, String kind, String label, Set<LocalDate> days, BigDecimal[] h) {
        }
        Map<String, Acc> acc = new LinkedHashMap<>();
        Acc total = new Acc(null, null, "All", new HashSet<>(), zeros());
        for (LogView l : logs) {
            String key;
            UUID id;
            String kind;
            String label;
            switch (by) {
                case PROJECT -> {
                    id = l.projectId();
                    kind = id == null ? null : "PROJECT";
                    key = String.valueOf(id);
                    label = l.projectCode() == null ? "No project" : l.projectCode();
                }
                case CATEGORY -> {
                    id = l.assetId() == null ? null : categoryIdOf.get(l.assetId());
                    kind = id == null ? null : "CATEGORY";
                    key = String.valueOf(id);
                    label = l.assetId() == null ? "Hired plant" : categoryOf.getOrDefault(l.assetId(), "");
                }
                default -> {
                    id = l.assetId() != null ? l.assetId() : l.hireId();
                    kind = l.assetId() != null ? "ASSET" : "HIRE";
                    key = String.valueOf(id);
                    label = (l.assetId() != null ? l.assetCode() : l.hireNumber()) + " " + l.machine();
                }
            }
            Acc a = acc.computeIfAbsent(key, k -> new Acc(id, kind, label, new HashSet<>(), zeros()));
            add(a.h(), l);
            a.days().add(l.logDate());
            add(total.h(), l);
            total.days().add(l.logDate());
        }
        List<UtilisationLine> lines = acc.values().stream().map(a -> line(a.id(), a.kind(), a.label(), a.days().size(), a.h()))
                .sorted(Comparator.comparing(UtilisationLine::worked).reversed().thenComparing(UtilisationLine::label)).toList();
        return new Utilisation(f, t, by, line(null, null, total.label(), total.days().size(), total.h()), lines);
    }

    /**
     * {@code GET /construction/projects/{id}/register?from=&to=}: the project's own period up to today by default. 400
     * {@code PERIOD_INVALID}; 404 {@code PROJECT_NOT_FOUND}.
     */
    public ProjectRegister register(UUID projectId, LocalDate from, LocalDate to) {
        scope.require(ProjectService.FEATURE, "Projects");
        Project p = projects.entity(projectId);
        LocalDate today = AppTime.today();
        LocalDate t = to != null ? to : p.getClosedOn() != null ? p.getClosedOn() : today;
        // a project not started yet (or cancelled before it did): from the last day, so its register is empty rather than refused
        LocalDate f = from != null ? from : p.getStartsOn().isAfter(t) && to == null ? t : p.getStartsOn();
        ConRules.period(f, t);
        Map<String, BigDecimal> cost = new TreeMap<>();
        List<ProjectService.AllocationView> allocations = new ArrayList<>();
        for (ProjectService.AllocationView a : projects.allocationRows(new ProjectService.AllocFilter(null, projectId, null, null, null))) {
            long days = ConRules.allocationDays(a.allocatedOn(), a.releasedOn(), today, f, t);
            if (days == 0) continue;
            BigDecimal c = ConRules.allocationCost(a.ratePerDay(), days);
            if (c != null) cost.merge(a.currency(), c, BigDecimal::add);
            allocations.add(new ProjectService.AllocationView(a.id(), a.projectId(), a.projectCode(), a.projectName(), a.assetId(), a.assetCode(),
                    a.assetName(), a.category(), a.assetBranchId(), a.assetBranchName(), a.allocatedOn(), a.releasedOn(), a.ratePerDay(), a.currency(),
                    days, c, a.note(), a.releaseNote(), a.version()));
        }
        List<HireService.HireView> hired = new ArrayList<>();
        if (scope.enabled(HireService.FEATURE)) {
            for (HireService.HireView h : hires.rows(null, null, projectId, null, null)) {
                long days = ConRules.daysIn(h.onHireOn(), h.offHiredOn(), today, f, t);
                if (days == 0) continue;
                BigDecimal c = ConRules.hireCost(h.rate(), h.rateUnit(), days);
                cost.merge(h.currency(), c, BigDecimal::add);
                hired.add(new HireService.HireView(h.id(), h.number(), h.supplierId(), h.supplierName(), h.branchId(), h.branchName(), h.projectId(),
                        h.projectCode(), h.description(), h.plantType(), h.supplierReference(), h.rate(), h.rateUnit(), h.currency(), h.onHireOn(),
                        h.expectedOffHireOn(), h.offHiredOn(), h.offHireReference(), h.state(), days, c, h.daysOverdue(), h.note(), h.version()));
            }
        }
        BigDecimal budget = p.getPlantBudget();
        boolean oneCurrency = cost.keySet().stream().allMatch(c -> c.equals(p.getCurrency()));
        BigDecimal spent = cost.getOrDefault(p.getCurrency(), BigDecimal.ZERO.setScale(2));
        BigDecimal remaining = budget == null || !oneCurrency ? null : budget.subtract(spent);
        BigDecimal[] h = zeros();
        Set<LocalDate> days = new HashSet<>();
        if (scope.enabled(FEATURE)) {
            for (LogView l : rows(new Filter(null, f, t, null, null, projectId, null, null))) {
                add(h, l);
                days.add(l.logDate());
            }
        }
        return new ProjectRegister(projects.get(projectId), f, t, AppTime.now(), allocations, hired, cost, budget, remaining,
                line(p.getId(), "PROJECT", p.getCode(), days.size(), h));
    }

    // ---- inside

    private PlantLog logOne(LocalDate day, LogItem i) {
        BigDecimal w = ConRules.hours(i.workedHours());
        BigDecimal idle = ConRules.hours(i.idleHours());
        BigDecimal down = ConRules.hours(i.downHours());
        ConRules.dayHours(w, idle, down);
        UUID project;
        if (i.assetId() != null) {
            AssetLedger.AssetRef a = ledger.reachable(i.assetId());
            if (!ConScope.SECTOR.equals(a.sectorCode())) {
                throw new ApiError(HttpStatus.CONFLICT, ProjectService.label(a) + " is not on the Construction register.", "ASSET_NOT_AVAILABLE");
            }
            project = i.projectId() != null ? projects.entity(i.projectId()).getId() : projects.projectOn(a.id(), day);
            if (exists("asset_id", a.id(), day)) {
                throw new ApiError(HttpStatus.CONFLICT, ProjectService.label(a) + " is logged for " + day + " already.", "LOG_EXISTS");
            }
        } else {
            PlantHire h = hires.entity(i.hireId());
            if (day.isBefore(h.getOnHireOn()) || (h.getOffHiredOn() != null && day.isAfter(h.getOffHiredOn()))) {
                throw new ApiError(HttpStatus.BAD_REQUEST, h.getNumber() + " was not on hire on " + day + ".", "DATE_INVALID");
            }
            project = i.projectId() != null ? projects.entity(i.projectId()).getId() : h.getProjectId();
            if (exists("hire_id", h.getId(), day)) throw new ApiError(HttpStatus.CONFLICT, h.getNumber() + " is logged for " + day + " already.", "LOG_EXISTS");
        }
        PlantLog l = new PlantLog();
        l.setId(JavaUtils.genId());
        l.setOrganisationId(CurrentUser.organisationId());
        l.setAssetId(i.assetId());
        l.setHireId(i.hireId());
        l.setProjectId(project);
        l.setLogDate(day);
        l.setWorkedHours(w);
        l.setIdleHours(idle);
        l.setDownHours(down);
        l.setOperatorName(ConRules.text(i.operatorName(), 120));
        l.setMeterReading(ConRules.reading(i.meterReading(), MAX_METER));
        l.setFuelLitres(ConRules.reading(i.fuelLitres(), MAX_FUEL));
        l.setNote(ConRules.text(i.note(), 500));
        cs.save(l);
        return l;
    }

    private boolean exists(String column, UUID id, LocalDate day) {
        Long n = cs.sql("SELECT count(*) FROM con_plant_log WHERE " + column + " = :id AND log_date = :d AND deleted_at IS NULL")
                .param("id", id).param("d", day).scalar(Long.class);
        return n != null && n > 0;
    }

    private static BigDecimal[] zeros() {
        return new BigDecimal[]{BigDecimal.ZERO.setScale(1), BigDecimal.ZERO.setScale(1), BigDecimal.ZERO.setScale(1)};
    }

    private static void add(BigDecimal[] h, LogView l) {
        h[0] = h[0].add(l.workedHours());
        h[1] = h[1].add(l.idleHours());
        h[2] = h[2].add(l.downHours());
    }

    private static UtilisationLine line(UUID id, String kind, String label, int days, BigDecimal[] h) {
        BigDecimal all = h[0].add(h[1]).add(h[2]);
        return new UtilisationLine(id, kind, label, days, h[0], h[1], h[2], ConRules.percent(h[0], all), ConRules.percent(h[0].add(h[1]), all));
    }

    /** The log, its machine in reach; 404 {@code LOG_NOT_FOUND} otherwise. */
    private PlantLog entity(UUID id) {
        PlantLog l = id == null ? null : cs.findById(PlantLog.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (l == null || rows(new Filter(List.of(id), null, null, null, null, null, null, null)).isEmpty()) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Log not found", "LOG_NOT_FOUND");
        }
        return l;
    }

    private record Filter(List<UUID> ids, LocalDate from, LocalDate to, UUID assetId, UUID hireId, UUID projectId, UUID branchId, String sector) {
    }

    /** The logs of machines in reach (an asset's branch and sector, a hire's site), newest first. */
    private List<LogView> rows(Filter f) {
        Map<String, Object> p = new HashMap<>();
        String where = scope.scopeOn("coalesce(a.branch_id, h.branch_id)", "coalesce(a.sector_code, 'CONSTRUCTION')", false, f.branchId(), f.sector(), p);
        String shown = scope.projectShown("pr", p);
        var q = cs.sql("""
                        SELECT l.id, l.log_date, l.asset_id, a.code, l.hire_id, h.number, coalesce(a.name, h.description), coalesce(a.branch_id, h.branch_id),
                               b.name, CASE WHEN %s THEN l.project_id END, CASE WHEN %s THEN pr.code END, l.worked_hours, l.idle_hours, l.down_hours, l.operator_name, l.meter_reading, l.fuel_litres,
                               l.note, l.version
                        FROM con_plant_log l LEFT JOIN asset a ON a.id = l.asset_id LEFT JOIN con_hire h ON h.id = l.hire_id
                             JOIN branch b ON b.id = coalesce(a.branch_id, h.branch_id) LEFT JOIN con_project pr ON pr.id = l.project_id
                        WHERE l.organisation_id = :org AND l.deleted_at IS NULL""".formatted(shown, shown) + where
                        + (f.ids() == null ? "" : " AND l.id IN (:ids)")
                        + (f.from() == null ? "" : " AND l.log_date >= :from")
                        + (f.to() == null ? "" : " AND l.log_date <= :to")
                        + (f.assetId() == null ? "" : " AND l.asset_id = :asset")
                        + (f.hireId() == null ? "" : " AND l.hire_id = :hire")
                        + (f.projectId() == null ? "" : " AND l.project_id = :project")
                        + " ORDER BY l.log_date DESC, coalesce(a.code, h.number) LIMIT " + ProjectService.MAX_ROWS)
                .param("org", CurrentUser.organisationId());
        p.forEach(q::param);
        if (f.ids() != null) q.param("ids", f.ids());
        if (f.from() != null) q.param("from", f.from());
        if (f.to() != null) q.param("to", f.to());
        if (f.assetId() != null) q.param("asset", f.assetId());
        if (f.hireId() != null) q.param("hire", f.hireId());
        if (f.projectId() != null) q.param("project", f.projectId());
        return q.list(r -> new LogView((UUID) r.get(0), ConScope.date(r.get(1)), (UUID) r.get(2), r.getString(3), (UUID) r.get(4), r.getString(5),
                r.getString(6), (UUID) r.get(7), r.getString(8), (UUID) r.get(9), r.getString(10), ConScope.decimal(r.get(11)),
                ConScope.decimal(r.get(12)), ConScope.decimal(r.get(13)), r.getString(14), ConScope.decimal(r.get(15)), ConScope.decimal(r.get(16)),
                r.getString(17), ((Number) r.get(18)).longValue()));
    }

    private void lock(com.pointregister.entities.BaseModel e, long version) {
        cs.getEm().refresh(e, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (version != e.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
    }
}
