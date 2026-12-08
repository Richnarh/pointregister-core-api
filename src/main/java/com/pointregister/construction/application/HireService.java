package com.pointregister.construction.application;

import com.pointregister.construction.domain.PlantHire;
import com.pointregister.construction.domain.Project;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.movement.application.ThirdPartyService;
import com.pointregister.movement.domain.ThirdParty;
import com.pointregister.organisation.application.OrgCounters;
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
import java.time.temporal.ChronoUnit;
import java.util.*;

/**
 * Plant hire (PLANT_HIRE): plant hired in from a supplier for a site and maybe a project, at a rate a day, week or
 * month, on hire from a day until it is off hired (overdue when still on hire past the expected day), with its cost pro
 * rata by day; and the idle plant of the register that could be hired out to other contractors through the bookings.
 */
@Service
@Transactional(readOnly = true)
public class HireService {
    static final String FEATURE = "PLANT_HIRE";
    private static final String COUNTER = "HIR";
    private static final Set<String> CLEARABLE = Set.of("projectId", "plantType", "supplierReference", "expectedOffHireOn", "note");

    private final CrudService cs;
    private final ConScope scope;
    private final ProjectService projects;
    private final ThirdPartyService thirdParties;
    private final OrgCounters counters;

    public HireService(CrudService cs, ConScope scope, ProjectService projects, ThirdPartyService thirdParties, OrgCounters counters) {
        this.cs = cs;
        this.scope = scope;
        this.projects = projects;
        this.thirdParties = thirdParties;
        this.counters = counters;
    }

    /** {@code days} and {@code cost}: on hire so far (to the day off hired, or today); {@code daysOverdue}: past the expected off-hire day. */
    public record HireView(UUID id, String number, UUID supplierId, String supplierName, UUID branchId, String branchName, UUID projectId,
                           String projectCode, String description, String plantType, String supplierReference, BigDecimal rate,
                           PlantHire.RateUnit rateUnit, String currency, LocalDate onHireOn, LocalDate expectedOffHireOn, LocalDate offHiredOn,
                           String offHireReference, ConRules.HireState state, long days, BigDecimal cost, long daysOverdue, String note, long version) {
    }

    /** {@code states}: how many in each; {@code onHireCost}: what the plant on hire has cost so far, by currency. */
    public record HireList(Map<ConRules.HireState, Integer> states, Map<String, BigDecimal> onHireCost, boolean truncated, PagedResult<HireView> hires) {
    }

    /** {@code branchId}: the project's site by default. */
    public record HireIn(UUID supplierId, UUID branchId, UUID projectId, String description, String plantType, String supplierReference, BigDecimal rate,
                         PlantHire.RateUnit rateUnit, String currency, LocalDate onHireOn, LocalDate expectedOffHireOn, String note) {
    }

    public record HireChangeIn(Long version, UUID branchId, UUID projectId, String description, String plantType, String supplierReference,
                               BigDecimal rate, PlantHire.RateUnit rateUnit, LocalDate onHireOn, LocalDate expectedOffHireOn, String note,
                               List<String> clear) {
    }

    /** {@code offHiredOn}: today by default; {@code offHireReference}: the supplier's off-hire number. */
    public record OffHireIn(Long version, LocalDate offHiredOn, String offHireReference, String note) {
    }

    /** Plant of the register doing nothing: not allocated, not out, nothing worked for {@code idleDays}. */
    public record IdlePlant(UUID assetId, String code, String name, String category, UUID branchId, String branchName, LocalDate lastWorkedOn,
                            Long idleDays, BigDecimal hireOutRate, BigDecimal internalRate, String currency) {
    }

    /**
     * {@code GET /construction/hires}: on hire first (overdue, then due off), then newest; by state, supplier, project,
     * {@code q} (number, description, supplier reference) and the switchers (on the site).
     */
    public HireList list(ConRules.HireState state, UUID supplierId, UUID projectId, String q, UUID branchId, String sector, Pageable pageable) {
        scope.require(FEATURE, "Plant hire");
        if (projectId != null) projects.entity(projectId);
        List<HireView> all = scope.constructionShown(sector) ? rows(null, supplierId, projectId, q, branchId) : List.of();
        Map<ConRules.HireState, Integer> states = new EnumMap<>(ConRules.HireState.class);
        for (ConRules.HireState s : ConRules.HireState.values()) states.put(s, 0);
        Map<String, BigDecimal> cost = new TreeMap<>();
        for (HireView h : all) {
            states.merge(h.state(), 1, Integer::sum);
            if (h.state() != ConRules.HireState.OFF_HIRED) cost.merge(h.currency(), h.cost(), BigDecimal::add);
        }
        List<HireView> shown = state == null ? all : all.stream().filter(h -> h.state() == state).toList();
        return new HireList(states, cost, all.size() >= ProjectService.MAX_ROWS, Pagination.page(shown, pageable));
    }

    public record Supplier(UUID id, String name, ThirdParty.Type type, String contactPerson, String phone) {
    }

    /**
     * {@code GET /construction/suppliers?q=}: the open third parties plant can be hired from, lessors first, then by name;
     * at most 200. For the hire form, so those who record hires need not manage third parties.
     */
    public List<Supplier> suppliers(String q) {
        scope.require(FEATURE, "Plant hire");
        String like = q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        var query = cs.sql("SELECT t.id, t.name, t.type, t.contact_person, t.phone FROM third_party t"
                        + " WHERE t.organisation_id = :org AND t.deleted_at IS NULL AND t.active"
                        + (like == null ? "" : " AND (lower(t.name) LIKE :q OR lower(coalesce(t.contact_person, '')) LIKE :q)")
                        + " ORDER BY (t.type <> 'LESSOR'), lower(t.name) LIMIT 200")
                .param("org", CurrentUser.organisationId());
        if (like != null) query.param("q", like);
        return query.list(r -> new Supplier((UUID) r.get(0), r.getString(1), ThirdParty.Type.valueOf(r.getString(2)), r.getString(3), r.getString(4)));
    }

    /** {@code GET /construction/hires/{id}}. 404 {@code HIRE_NOT_FOUND}. */
    public HireView get(UUID id) {
        scope.require(FEATURE, "Plant hire");
        return view(entity(id).getId());
    }

    /**
     * {@code POST /construction/hires}: plant on hire from a supplier. 400 {@code SUPPLIER_REQUIRED},
     * {@code BRANCH_REQUIRED}, {@code DESCRIPTION_REQUIRED}, {@code RATE_REQUIRED}, {@code AMOUNT_INVALID},
     * {@code CURRENCY_INVALID}, {@code DATES_REQUIRED}, {@code DATE_IN_FUTURE}, {@code PERIOD_INVALID},
     * {@code TEXT_TOO_LONG}; 404 {@code THIRD_PARTY_NOT_FOUND}, {@code BRANCH_NOT_FOUND}, {@code PROJECT_NOT_FOUND}; 409
     * {@code PROJECT_CLOSED}, {@code THIRD_PARTY_CLOSED}.
     */
    @Transactional
    public HireView create(HireIn in) {
        scope.require(FEATURE, "Plant hire");
        if (in == null || in.supplierId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the supplier.", "SUPPLIER_REQUIRED");
        ThirdPartyService.ThirdPartyView supplier = thirdParties.get(in.supplierId());
        if (!supplier.active()) throw new ApiError(HttpStatus.CONFLICT, supplier.name() + " is closed: reopen it to hire from it.", "THIRD_PARTY_CLOSED");
        Project project = in.projectId() == null ? null : projects.entity(in.projectId());
        if (in.branchId() == null && project == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the site.", "BRANCH_REQUIRED");
        UUID branch = in.branchId() != null ? projects.site(in.branchId()) : project.getBranchId();
        String description = ConRules.required(in.description(), 200, "Describe the machine.", "DESCRIPTION_REQUIRED");
        if (in.rate() == null || in.rateUnit() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the rate and its unit.", "RATE_REQUIRED");
        if (in.onHireOn() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the day it came on hire.", "DATES_REQUIRED");
        LocalDate today = AppTime.today();
        LocalDate on = ConRules.notFuture(in.onHireOn(), today, "The day it came on hire");
        ConRules.period(on, in.expectedOffHireOn());
        if (project != null) ProjectService.requireOpen(project);
        PlantHire h = new PlantHire();
        h.setId(JavaUtils.genId());
        h.setOrganisationId(CurrentUser.organisationId());
        h.setNumber(ConRules.hireNumber(today.getYear(), counters.next(CurrentUser.organisationId(), COUNTER + "-" + today.getYear())));
        h.setSupplierId(in.supplierId());
        h.setBranchId(branch);
        h.setProjectId(project == null ? null : project.getId());
        h.setDescription(description);
        h.setPlantType(ConRules.text(in.plantType(), 80));
        h.setSupplierReference(ConRules.text(in.supplierReference(), 60));
        h.setRate(ConRules.amount(in.rate()));
        h.setRateUnit(in.rateUnit());
        h.setCurrency(ConRules.currency(in.currency() != null ? in.currency() : project != null ? project.getCurrency() : "GHS"));
        h.setOnHireOn(on);
        h.setExpectedOffHireOn(in.expectedOffHireOn());
        h.setStatus(PlantHire.Status.ON_HIRE);
        h.setNote(ConRules.text(in.note(), 1000));
        cs.save(h);
        cs.flush();
        return view(h.getId());
    }

    /**
     * {@code PATCH /construction/hires/{id}}: while on hire; {@code clear} empties projectId, plantType,
     * supplierReference, expectedOffHireOn or note. 400 {@code VERSION_REQUIRED}, {@code CLEAR_NOT_ALLOWED},
     * {@code PERIOD_INVALID}, {@code DATE_IN_FUTURE}, {@code DATE_INVALID}; 404 {@code HIRE_NOT_FOUND},
     * {@code PROJECT_NOT_FOUND}, {@code BRANCH_NOT_FOUND}; 409 {@code VERSION_CONFLICT}, {@code HIRE_OFF_HIRED},
     * {@code PROJECT_CLOSED}.
     */
    @Transactional
    public HireView change(UUID id, HireChangeIn in) {
        scope.require(FEATURE, "Plant hire");
        PlantHire h = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        List<String> clear = in.clear() == null ? List.of() : in.clear();
        for (String c : clear) if (!CLEARABLE.contains(c)) throw new ApiError(HttpStatus.BAD_REQUEST, c + " cannot be cleared.", "CLEAR_NOT_ALLOWED");
        Project project = in.projectId() == null ? null : projects.entity(in.projectId());
        UUID branch = in.branchId() == null ? null : projects.site(in.branchId());
        String description = ConRules.text(in.description(), 200);
        BigDecimal rate = ConRules.amount(in.rate());
        LocalDate today = AppTime.today();
        if (in.onHireOn() != null) ConRules.notFuture(in.onHireOn(), today, "The day it came on hire");
        lock(h, in.version());
        requireOnHire(h);
        if (project != null) ProjectService.requireOpen(project);
        LocalDate on = in.onHireOn() != null ? in.onHireOn() : h.getOnHireOn();
        LocalDate expected = clear.contains("expectedOffHireOn") ? null : in.expectedOffHireOn() != null ? in.expectedOffHireOn() : h.getExpectedOffHireOn();
        ConRules.period(on, expected);
        LocalDate firstLog = firstLog(h.getId());
        ConRules.notBefore(firstLog, on, "Its plant logs start on " + firstLog + ": it was on hire by then.");
        if (branch != null) h.setBranchId(branch);
        if (project != null) h.setProjectId(project.getId());
        if (description != null) h.setDescription(description);
        if (in.plantType() != null) h.setPlantType(ConRules.text(in.plantType(), 80));
        if (in.supplierReference() != null) h.setSupplierReference(ConRules.text(in.supplierReference(), 60));
        if (rate != null) h.setRate(rate);
        if (in.rateUnit() != null) h.setRateUnit(in.rateUnit());
        h.setOnHireOn(on);
        h.setExpectedOffHireOn(expected);
        if (in.note() != null) h.setNote(ConRules.text(in.note(), 1000));
        if (clear.contains("projectId")) h.setProjectId(null);
        if (clear.contains("plantType")) h.setPlantType(null);
        if (clear.contains("supplierReference")) h.setSupplierReference(null);
        if (clear.contains("note")) h.setNote(null);
        cs.save(h);
        cs.flush();
        return view(h.getId());
    }

    /**
     * {@code POST /construction/hires/{id}/off-hire}: back to the supplier on a day. 400 {@code VERSION_REQUIRED},
     * {@code DATE_IN_FUTURE}, {@code DATE_INVALID}, {@code TEXT_TOO_LONG}; 404 {@code HIRE_NOT_FOUND}; 409
     * {@code VERSION_CONFLICT}, {@code HIRE_OFF_HIRED}.
     */
    @Transactional
    public HireView offHire(UUID id, OffHireIn in) {
        scope.require(FEATURE, "Plant hire");
        PlantHire h = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        LocalDate today = AppTime.today();
        LocalDate on = ConRules.notFuture(in.offHiredOn() == null ? today : in.offHiredOn(), today, "The day it went off hire");
        String reference = ConRules.text(in.offHireReference(), 60);
        String note = ConRules.text(in.note(), 1000);
        lock(h, in.version());
        requireOnHire(h);
        ConRules.notBefore(on, h.getOnHireOn(), "It cannot go off hire before it came on hire (" + h.getOnHireOn() + ").");
        LocalDate lastLog = cs.sql("SELECT max(log_date) FROM con_plant_log WHERE hire_id = :h AND deleted_at IS NULL").param("h", h.getId())
                .list(r -> ConScope.date(r.get(0))).stream().filter(Objects::nonNull).findFirst().orElse(null);
        if (lastLog != null && on.isBefore(lastLog)) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "It was logged on " + lastLog + ": it was on hire until then.", "DATE_INVALID");
        }
        h.setStatus(PlantHire.Status.OFF_HIRED);
        h.setOffHiredOn(on);
        h.setOffHireReference(reference);
        if (note != null) h.setNote(note);
        cs.save(h);
        cs.flush();
        return view(h.getId());
    }

    /**
     * {@code GET /construction/plant/idle?branchId=&sector=&days=}: plant, site vehicles, formwork and cabins on the
     * register (in use or in store) not allocated to a project, not out on a booking and with no hours worked for
     * {@code days} (14 by default), longest idle first: what could be hired out. At most 200.
     */
    public List<IdlePlant> idle(UUID branchId, String sector, Integer days) {
        scope.require(FEATURE, "Plant hire");
        int d = days == null ? 14 : days;
        if (d < 1 || d > 365) throw new ApiError(HttpStatus.BAD_REQUEST, "Idle for 1 to 365 days.", "DAYS_INVALID");
        Map<String, Object> p = new HashMap<>();
        String where = scope.scope(branchId, sector, p);
        LocalDate today = AppTime.today();
        var q = cs.sql("""
                        SELECT a.id, a.code, a.name, c.name, a.branch_id, b.name, a.attributes ->> 'daily_rate', a.attributes ->> 'internal_rate', a.currency,
                               (SELECT max(g.log_date) FROM con_plant_log g WHERE g.asset_id = a.id AND g.worked_hours > 0 AND g.deleted_at IS NULL) AS last_worked,
                               a.acquisition_date
                        FROM asset a JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id
                        WHERE a.organisation_id = :org AND a.deleted_at IS NULL AND a.sector_code = 'CONSTRUCTION'
                          AND a.status IN ('IN_USE', 'IN_STORE')
                          AND (a.category_id IN """ + ConScope.category("PLANT") + " OR a.category_id IN " + ConScope.category("SITE_VEHICLES")
                        + " OR a.category_id IN " + ConScope.category("ACCESS_FORMWORK") + " OR a.category_id IN " + ConScope.category("SITE_CABINS") + """
                        )
                          AND NOT EXISTS (SELECT 1 FROM con_allocation x WHERE x.asset_id = a.id AND x.released_on IS NULL AND x.deleted_at IS NULL)
                          AND NOT EXISTS (SELECT 1 FROM booking_item i JOIN booking k ON k.id = i.booking_id
                                          WHERE i.asset_id = a.id AND k.status = 'CHECKED_OUT' AND NOT i.returned AND k.deleted_at IS NULL)
                          AND NOT EXISTS (SELECT 1 FROM con_plant_log g WHERE g.asset_id = a.id AND g.worked_hours > 0 AND g.deleted_at IS NULL
                                          AND g.log_date > :since)""" + where
                        + " ORDER BY last_worked NULLS FIRST, a.code LIMIT 200")
                .param("org", CurrentUser.organisationId()).param("since", today.minusDays(d));
        p.forEach(q::param);
        return q.list(r -> {
            LocalDate last = ConScope.date(r.get(9));
            LocalDate since = last != null ? last : ConScope.date(r.get(10));
            return new IdlePlant((UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), (UUID) r.get(4), r.getString(5), last,
                    since == null ? null : Math.max(0, ChronoUnit.DAYS.between(since, today)), decimal(r.getString(6)), decimal(r.getString(7)),
                    r.getString(8));
        });
    }

    // ---- shared with the pack

    /** The hire, its site in reach and the Construction sector reached; 404 {@code HIRE_NOT_FOUND} otherwise. */
    PlantHire entity(UUID id) {
        PlantHire h = id == null ? null : cs.findById(PlantHire.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (h == null || !scope.reaches(h.getBranchId(), ConScope.SECTOR)) throw new ApiError(HttpStatus.NOT_FOUND, "Hire not found", "HIRE_NOT_FOUND");
        return h;
    }

    /** The hires in reach (on hire first: overdue, due off, then the rest; then newest), at most {@link ProjectService#MAX_ROWS}. */
    List<HireView> rows(List<UUID> only, UUID supplierId, UUID projectId, String q, UUID branchId) {
        Map<String, Object> p = new HashMap<>();
        String where = scope.scopeOn("h.branch_id", "NULL", true, branchId, null, p);
        String shown = scope.projectShown("pr", p);
        String like = q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        var query = cs.sql("""
                        SELECT h.id, h.number, h.supplier_id, t.name, h.branch_id, b.name, CASE WHEN %s THEN h.project_id END,
                               CASE WHEN %s THEN pr.code END, h.description, h.plant_type,
                               h.supplier_reference, h.rate, h.rate_unit, h.currency, h.on_hire_on, h.expected_off_hire_on, h.off_hired_on,
                               h.off_hire_reference, h.status, h.note, h.version
                        FROM con_hire h JOIN third_party t ON t.id = h.supplier_id JOIN branch b ON b.id = h.branch_id
                             LEFT JOIN con_project pr ON pr.id = h.project_id
                        WHERE h.organisation_id = :org AND h.deleted_at IS NULL""".formatted(shown, shown) + where
                        + (only == null ? "" : " AND h.id IN (:only)")
                        + (supplierId == null ? "" : " AND h.supplier_id = :supplier")
                        + (projectId == null ? "" : " AND h.project_id = :project")
                        + (like == null ? "" : " AND (lower(h.number) LIKE :q OR lower(h.description) LIKE :q OR lower(coalesce(h.supplier_reference, '')) LIKE :q"
                        + " OR lower(t.name) LIKE :q)")
                        + " ORDER BY (h.status = 'OFF_HIRED'), h.expected_off_hire_on NULLS LAST, h.on_hire_on DESC LIMIT " + ProjectService.MAX_ROWS)
                .param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (only != null) query.param("only", only);
        if (supplierId != null) query.param("supplier", supplierId);
        if (projectId != null) query.param("project", projectId);
        if (like != null) query.param("q", like);
        LocalDate today = AppTime.today();
        return query.list(r -> {
            BigDecimal rate = ConScope.decimal(r.get(11));
            PlantHire.RateUnit unit = PlantHire.RateUnit.valueOf(r.getString(12));
            LocalDate on = ConScope.date(r.get(14));
            LocalDate expected = ConScope.date(r.get(15));
            LocalDate off = ConScope.date(r.get(16));
            PlantHire.Status status = PlantHire.Status.valueOf(r.getString(18));
            long days = ConRules.daysIn(on, off, today, null, null);
            long overdue = status == PlantHire.Status.ON_HIRE && expected != null && expected.isBefore(today) ? ChronoUnit.DAYS.between(expected, today) : 0;
            return new HireView((UUID) r.get(0), r.getString(1), (UUID) r.get(2), r.getString(3), (UUID) r.get(4), r.getString(5), (UUID) r.get(6),
                    r.getString(7), r.getString(8), r.getString(9), r.getString(10), rate, unit, r.getString(13), on, expected, off, r.getString(17),
                    ConRules.hireState(status, expected, today), days, ConRules.hireCost(rate, unit, days), overdue, r.getString(19),
                    ((Number) r.get(20)).longValue());
        });
    }

    // ---- inside

    private HireView view(UUID id) {
        return rows(List.of(id), null, null, null, null).getFirst();
    }

    private LocalDate firstLog(UUID hireId) {
        return cs.sql("SELECT min(log_date) FROM con_plant_log WHERE hire_id = :h AND deleted_at IS NULL").param("h", hireId)
                .list(r -> ConScope.date(r.get(0))).stream().filter(Objects::nonNull).findFirst().orElse(null);
    }

    private static void requireOnHire(PlantHire h) {
        if (h.getStatus() == PlantHire.Status.OFF_HIRED) throw new ApiError(HttpStatus.CONFLICT, "It is off hire already.", "HIRE_OFF_HIRED");
    }

    private static BigDecimal decimal(String v) {
        try {
            return v == null || v.isBlank() ? null : new BigDecimal(v.strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void lock(com.pointregister.entities.BaseModel e, long version) {
        cs.getEm().refresh(e, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (version != e.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
    }
}
