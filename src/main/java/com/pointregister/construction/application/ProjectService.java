package com.pointregister.construction.application;

import com.pointregister.asset.application.AssetHold;
import com.pointregister.asset.application.AssetLedger;
import com.pointregister.asset.domain.Asset;
import com.pointregister.catalogue.application.SectorFeatures;
import com.pointregister.construction.domain.Allocation;
import com.pointregister.construction.domain.Project;
import com.pointregister.construction.domain.PlantHire;
import com.pointregister.exception.ApiError;
import com.pointregister.factory.CrudService;
import com.pointregister.factory.Pagination;
import com.pointregister.organisation.application.BranchService;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.AppTime;
import com.pointregister.utils.CurrentUser;
import com.pointregister.utils.JavaUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * Projects and their plant (PROJECT_PLANT): the contracts and jobs with their site (a branch), client, dates and plant
 * budget; the assets allocated to each from a day until released (one project at a time), at a rate a day charged to
 * the project (the asset's internal rate by default); a transfer from one project to another on a day. An allocated
 * asset is held against leaving the register until it is released. Plant goes between sites through the movements as
 * usual: its allocation follows it.
 */
@Service
@Transactional(readOnly = true)
public class ProjectService {
    static final String FEATURE = "PROJECT_PLANT";
    static final String HOLD_KIND = "PROJECT_ALLOCATION";
    static final int MAX_ROWS = 5000;
    private static final Set<String> CLEARABLE = Set.of("clientName", "siteManager", "endsOn", "plantBudget", "note");

    private final CrudService cs;
    private final ConScope scope;
    private final AssetLedger ledger;
    private final BranchService branches;
    private final StatutoryService statutory;

    public ProjectService(CrudService cs, ConScope scope, AssetLedger ledger, BranchService branches, @Lazy StatutoryService statutory) {
        this.cs = cs;
        this.scope = scope;
        this.ledger = ledger;
        this.branches = branches;
        this.statutory = statutory;
    }

    /**
     * {@code plantOn}: assets allocated now; {@code hiresOn}: hired-in plant on hire for it now. {@code spent}: the plant
     * cost so far (allocations at their rate, hires pro rata, to today or the day it closed) in the project's currency;
     * {@code spentByCurrency}: the same by currency, with hires in other currencies (as in its register).
     */
    public record ProjectView(UUID id, String code, String name, String clientName, String siteManager, UUID branchId, String branchName,
                              Project.Status status, LocalDate startsOn, LocalDate endsOn, LocalDate closedOn, BigDecimal plantBudget, String currency,
                              String note, int plantOn, int hiresOn, BigDecimal spent, Map<String, BigDecimal> spentByCurrency, long version) {
    }

    public record ProjectList(Map<Project.Status, Integer> states, boolean truncated, PagedResult<ProjectView> projects) {
    }

    /** {@code status}: ACTIVE by default (PLANNED or ON_HOLD also); {@code currency}: of its budget and internal charges. */
    public record ProjectIn(UUID branchId, String code, String name, String clientName, String siteManager, Project.Status status, LocalDate startsOn,
                            LocalDate endsOn, BigDecimal plantBudget, String currency, String note) {
    }

    public record ProjectChangeIn(Long version, UUID branchId, String code, String name, String clientName, String siteManager, Project.Status status,
                                  LocalDate startsOn, LocalDate endsOn, BigDecimal plantBudget, String note, List<String> clear) {
    }

    /** {@code status}: COMPLETED or CANCELLED; {@code closedOn}: today by default. */
    public record CloseIn(Long version, Project.Status status, LocalDate closedOn) {
    }

    public record VersionIn(Long version) {
    }

    /** {@code days} and {@code cost}: charged to the project so far (to today, or to the day before release). */
    public record AllocationView(UUID id, UUID projectId, String projectCode, String projectName, UUID assetId, String assetCode, String assetName,
                                 String category, UUID assetBranchId, String assetBranchName, LocalDate allocatedOn, LocalDate releasedOn,
                                 BigDecimal ratePerDay, String currency, long days, BigDecimal cost, String note, String releaseNote, long version) {
    }

    public record AllocationList(int open, boolean truncated, PagedResult<AllocationView> allocations) {
    }

    /** {@code ratePerDay}: each asset's internal rate by default; {@code allocatedOn}: today by default. */
    public record AllocateIn(List<UUID> assetIds, LocalDate allocatedOn, BigDecimal ratePerDay, String note) {
    }

    public record ReleaseIn(Long version, LocalDate releasedOn, String note) {
    }

    /** Released from this project and allocated to {@code projectId} on {@code on} (today by default), at the same rate unless one is given. */
    public record TransferIn(Long version, UUID projectId, LocalDate on, BigDecimal ratePerDay, String note) {
    }

    // ---- projects

    /** {@code GET /construction/projects}: open ones first by code; by status, {@code q} (code, name, client) and the switchers. */
    public ProjectList list(Project.Status status, String q, UUID branchId, String sector, Pageable pageable) {
        scope.require(FEATURE, "Projects");
        List<ProjectView> all = scope.constructionShown(sector) ? rows(null, q, branchId) : List.of();
        Map<Project.Status, Integer> states = new EnumMap<>(Project.Status.class);
        for (Project.Status s : Project.Status.values()) states.put(s, 0);
        all.forEach(p -> states.merge(p.status(), 1, Integer::sum));
        List<ProjectView> shown = status == null ? all : all.stream().filter(p -> p.status() == status).toList();
        return new ProjectList(states, all.size() >= MAX_ROWS, Pagination.page(shown, pageable));
    }

    /** {@code GET /construction/projects/{id}}. 404 {@code PROJECT_NOT_FOUND}. */
    public ProjectView get(UUID id) {
        scope.require(FEATURE, "Projects");
        return view(entity(id).getId());
    }

    /**
     * {@code POST /construction/projects}. 400 {@code BRANCH_REQUIRED}, {@code CODE_REQUIRED}, {@code NAME_REQUIRED},
     * {@code DATES_REQUIRED}, {@code PERIOD_INVALID}, {@code STATUS_INVALID}, {@code AMOUNT_INVALID},
     * {@code CURRENCY_INVALID}, {@code TEXT_TOO_LONG}; 404 {@code BRANCH_NOT_FOUND}; 409 {@code PROJECT_EXISTS}.
     */
    @Transactional
    public ProjectView create(ProjectIn in) {
        scope.require(FEATURE, "Projects");
        if (in == null || in.branchId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the site.", "BRANCH_REQUIRED");
        UUID branch = site(in.branchId());
        String code = ConRules.code(in.code());
        String name = ConRules.required(in.name(), 160, "Name the project.", "NAME_REQUIRED");
        if (in.startsOn() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Give the day the project starts.", "DATES_REQUIRED");
        ConRules.period(in.startsOn(), in.endsOn());
        Project.Status status = ConRules.status(in.status());
        Project p = new Project();
        p.setId(JavaUtils.genId());
        p.setOrganisationId(CurrentUser.organisationId());
        p.setBranchId(branch);
        p.setCode(code);
        p.setName(name);
        p.setClientName(ConRules.text(in.clientName(), 160));
        p.setSiteManager(ConRules.text(in.siteManager(), 120));
        p.setStatus(status == null ? Project.Status.ACTIVE : status);
        p.setStartsOn(in.startsOn());
        p.setEndsOn(in.endsOn());
        p.setPlantBudget(ConRules.amount(in.plantBudget()));
        p.setCurrency(ConRules.currency(in.currency() == null ? "GHS" : in.currency()));
        p.setNote(ConRules.text(in.note(), 1000));
        requireNewCode(code, null);
        cs.save(p);
        cs.flush();
        return view(p.getId());
    }

    /**
     * {@code PATCH /construction/projects/{id}}: only what is sent changes; {@code clear} empties clientName,
     * siteManager, endsOn, plantBudget or note. A closed project is reopened first. 400 {@code VERSION_REQUIRED},
     * {@code CLEAR_NOT_ALLOWED}, {@code STATUS_INVALID}, {@code PERIOD_INVALID}; 404 {@code PROJECT_NOT_FOUND},
     * {@code BRANCH_NOT_FOUND}; 409 {@code VERSION_CONFLICT}, {@code PROJECT_CLOSED}, {@code PROJECT_EXISTS}.
     */
    @Transactional
    public ProjectView change(UUID id, ProjectChangeIn in) {
        scope.require(FEATURE, "Projects");
        Project p = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        List<String> clear = in.clear() == null ? List.of() : in.clear();
        for (String c : clear) if (!CLEARABLE.contains(c)) throw new ApiError(HttpStatus.BAD_REQUEST, c + " cannot be cleared.", "CLEAR_NOT_ALLOWED");
        Project.Status status = ConRules.status(in.status());
        UUID branch = in.branchId() == null ? null : site(in.branchId());
        String code = in.code() == null ? null : ConRules.code(in.code());
        String name = ConRules.text(in.name(), 160);
        lock(p, in.version());
        if (!ConRules.open(p.getStatus())) throw new ApiError(HttpStatus.CONFLICT, "This project is closed: reopen it first.", "PROJECT_CLOSED");
        LocalDate starts = in.startsOn() != null ? in.startsOn() : p.getStartsOn();
        LocalDate ends = clear.contains("endsOn") ? null : in.endsOn() != null ? in.endsOn() : p.getEndsOn();
        ConRules.period(starts, ends);
        if (code != null && !code.equalsIgnoreCase(p.getCode())) requireNewCode(code, p.getId());
        if (branch != null) p.setBranchId(branch);
        if (code != null) p.setCode(code);
        if (name != null) p.setName(name);
        if (in.clientName() != null) p.setClientName(ConRules.text(in.clientName(), 160));
        if (in.siteManager() != null) p.setSiteManager(ConRules.text(in.siteManager(), 120));
        if (status != null) p.setStatus(status);
        p.setStartsOn(starts);
        p.setEndsOn(ends);
        if (in.plantBudget() != null) p.setPlantBudget(ConRules.amount(in.plantBudget()));
        if (in.note() != null) p.setNote(ConRules.text(in.note(), 1000));
        if (clear.contains("clientName")) p.setClientName(null);
        if (clear.contains("siteManager")) p.setSiteManager(null);
        if (clear.contains("plantBudget")) p.setPlantBudget(null);
        if (clear.contains("note")) p.setNote(null);
        cs.save(p);
        cs.flush();
        return view(p.getId());
    }

    /**
     * {@code POST /construction/projects/{id}/close}: completed or cancelled, once its plant is released and its hires
     * off hire. 400 {@code VERSION_REQUIRED}, {@code STATUS_INVALID}, {@code DATE_IN_FUTURE}, {@code DATE_INVALID}; 404
     * {@code PROJECT_NOT_FOUND}; 409 {@code VERSION_CONFLICT}, {@code PROJECT_CLOSED}, {@code PROJECT_HAS_PLANT}.
     */
    @Transactional
    public ProjectView close(UUID id, CloseIn in) {
        scope.require(FEATURE, "Projects");
        Project p = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (in.status() != Project.Status.COMPLETED && in.status() != Project.Status.CANCELLED) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "A project closes COMPLETED or CANCELLED.", "STATUS_INVALID");
        }
        LocalDate today = AppTime.today();
        LocalDate on = ConRules.notFuture(in.closedOn() == null ? today : in.closedOn(), today, "The day it closed");
        lock(p, in.version());
        if (!ConRules.open(p.getStatus())) throw new ApiError(HttpStatus.CONFLICT, "This project is closed already.", "PROJECT_CLOSED");
        // a project can be cancelled before it starts; it completes only once it has
        if (in.status() == Project.Status.COMPLETED) ConRules.notBefore(on, p.getStartsOn(), "A project cannot complete before it starts.");
        Long plant = cs.sql("""
                        SELECT (SELECT count(*) FROM con_allocation WHERE project_id = :p AND released_on IS NULL AND deleted_at IS NULL)
                             + (SELECT count(*) FROM con_hire WHERE project_id = :p AND status = 'ON_HIRE' AND deleted_at IS NULL)""")
                .param("p", p.getId()).scalar(Long.class);
        if (plant != null && plant > 0) {
            throw new ApiError(HttpStatus.CONFLICT, plant + " allocated or hired machines are still on this project: release them or take them off hire first.",
                    "PROJECT_HAS_PLANT");
        }
        p.setStatus(in.status());
        p.setClosedOn(on);
        cs.save(p);
        cs.flush();
        return view(p.getId());
    }

    /** {@code POST /construction/projects/{id}/reopen}: active again. 409 {@code PROJECT_OPEN}, {@code VERSION_CONFLICT}. */
    @Transactional
    public ProjectView reopen(UUID id, VersionIn in) {
        scope.require(FEATURE, "Projects");
        Project p = entity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        lock(p, in.version());
        if (ConRules.open(p.getStatus())) throw new ApiError(HttpStatus.CONFLICT, "This project is open.", "PROJECT_OPEN");
        p.setStatus(Project.Status.ACTIVE);
        p.setClosedOn(null);
        cs.save(p);
        cs.flush();
        return view(p.getId());
    }

    // ---- allocations

    /**
     * {@code GET /construction/allocations}: the assets allocated (open first, then newest); by project, asset,
     * {@code open} and the switchers (on the asset).
     */
    public AllocationList allocations(UUID projectId, UUID assetId, Boolean open, UUID branchId, String sector, Pageable pageable) {
        scope.require(FEATURE, "Projects");
        if (projectId != null) entity(projectId);
        List<AllocationView> all = allocationRows(new AllocFilter(null, projectId, assetId, branchId, sector));
        List<AllocationView> shown = open == null ? all : all.stream().filter(a -> (a.releasedOn() == null) == open).toList();
        int n = (int) all.stream().filter(a -> a.releasedOn() == null).count();
        return new AllocationList(n, all.size() >= MAX_ROWS, Pagination.page(shown, pageable));
    }

    /** {@code GET /construction/allocations/{id}}. 404 {@code ALLOCATION_NOT_FOUND}. */
    public AllocationView allocation(UUID id) {
        scope.require(FEATURE, "Projects");
        return allocationRows(new AllocFilter(List.of(allocationEntity(id).getId()), null, null, null, null)).getFirst();
    }

    /**
     * {@code POST /construction/projects/{id}/allocations}: these assets to the project from a day. 400
     * {@code ITEMS_REQUIRED}, {@code TOO_MANY_ITEMS}, {@code DATE_IN_FUTURE}, {@code AMOUNT_INVALID}; 404
     * {@code PROJECT_NOT_FOUND}, {@code ASSET_NOT_FOUND}; 409 {@code PROJECT_CLOSED}, {@code ASSET_NOT_AVAILABLE},
     * {@code ASSET_ALLOCATED}, {@code NOT_FIT_FOR_USE}, {@code ASSET_HELD}.
     */
    @Transactional
    public List<AllocationView> allocate(UUID projectId, AllocateIn in) {
        scope.require(FEATURE, "Projects");
        Project p = entity(projectId);
        List<UUID> ids = new ArrayList<>(new LinkedHashSet<>(in == null || in.assetIds() == null ? List.<UUID>of()
                : in.assetIds().stream().filter(Objects::nonNull).toList()));
        if (ids.isEmpty()) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose what is allocated.", "ITEMS_REQUIRED");
        if (ids.size() > 100) throw new ApiError(HttpStatus.BAD_REQUEST, "Allocate at most 100 at once.", "TOO_MANY_ITEMS");
        LocalDate today = AppTime.today();
        LocalDate on = ConRules.notFuture(in.allocatedOn() == null ? today : in.allocatedOn(), today, "The day it was allocated");
        BigDecimal rate = ConRules.amount(in.ratePerDay());
        String note = ConRules.text(in.note(), 500);
        requireOpen(p);
        List<UUID> made = new ArrayList<>();
        for (UUID id : ids.stream().sorted().toList()) made.add(allocateOne(p, id, on, rate, note).getId());
        cs.flush();
        return allocationRows(new AllocFilter(made, null, null, null, null));
    }

    /**
     * {@code POST /construction/allocations/{id}/release}: back from the project on a day. 400 {@code VERSION_REQUIRED},
     * {@code DATE_IN_FUTURE}, {@code DATE_INVALID}; 404 {@code ALLOCATION_NOT_FOUND}; 409 {@code VERSION_CONFLICT},
     * {@code ALLOCATION_RELEASED}.
     */
    @Transactional
    public AllocationView release(UUID id, ReleaseIn in) {
        scope.require(FEATURE, "Projects");
        Allocation a = allocationEntity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        LocalDate today = AppTime.today();
        LocalDate on = ConRules.notFuture(in.releasedOn() == null ? today : in.releasedOn(), today, "The day it was released");
        String note = ConRules.text(in.note(), 500);
        lock(a, in.version());
        releaseOne(a, on, note);
        cs.flush();
        return allocationRows(new AllocFilter(List.of(a.getId()), null, null, null, null)).getFirst();
    }

    /**
     * {@code POST /construction/allocations/{id}/transfer}: from this project to another on a day (the day is the new
     * project's; the rate is kept unless given, and must be given when the projects' currencies differ). 400
     * {@code VERSION_REQUIRED}, {@code PROJECT_REQUIRED}, {@code DATE_IN_FUTURE}, {@code DATE_INVALID}, {@code RATE_REQUIRED};
     * 404 {@code ALLOCATION_NOT_FOUND}, {@code PROJECT_NOT_FOUND}; 409 {@code VERSION_CONFLICT},
     * {@code ALLOCATION_RELEASED}, {@code SAME_PROJECT}, {@code PROJECT_CLOSED}, {@code NOT_FIT_FOR_USE}.
     */
    @Transactional
    public AllocationView transfer(UUID id, TransferIn in) {
        scope.require(FEATURE, "Projects");
        Allocation a = allocationEntity(id);
        if (in == null || in.version() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Send the version you read.", "VERSION_REQUIRED");
        if (in.projectId() == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose the project it goes to.", "PROJECT_REQUIRED");
        Project to = entity(in.projectId());
        LocalDate today = AppTime.today();
        LocalDate on = ConRules.notFuture(in.on() == null ? today : in.on(), today, "The day of the transfer");
        BigDecimal rate = ConRules.amount(in.ratePerDay());
        String note = ConRules.text(in.note(), 500);
        lock(a, in.version());
        if (to.getId().equals(a.getProjectId())) throw new ApiError(HttpStatus.CONFLICT, "It is on that project already.", "SAME_PROJECT");
        requireOpen(to);
        Project from = cs.findById(Project.class, a.getProjectId()).orElseThrow();
        // a rate is in its project's currency: one kept across currencies would be wrong
        if (rate == null && a.getRatePerDay() != null && !Objects.equals(from.getCurrency(), to.getCurrency())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "Give its rate a day in " + to.getCurrency() + ", the currency of " + to.getCode() + ".",
                    "RATE_REQUIRED");
        }
        BigDecimal keep = rate != null ? rate : a.getRatePerDay();
        if (!on.isAfter(a.getAllocatedOn())) {
            throw new ApiError(HttpStatus.BAD_REQUEST, "It came to this project on " + a.getAllocatedOn()
                    + ": it can be transferred from the day after.", "DATE_INVALID");
        }
        releaseOne(a, on, note != null ? note : "Transferred to " + to.getCode());
        cs.flush();
        Allocation made = allocateOne(to, a.getAssetId(), on, keep, note != null ? note : "From " + from.getCode());
        cs.flush();
        return allocationRows(new AllocFilter(List.of(made.getId()), null, null, null, null)).getFirst();
    }

    // ---- shared with the pack

    /** The project, its site in reach and the Construction sector reached; 404 {@code PROJECT_NOT_FOUND} otherwise. */
    Project entity(UUID id) {
        Project p = id == null ? null : cs.findById(Project.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (p == null || !scope.reaches(p.getBranchId(), ConScope.SECTOR)) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Project not found", "PROJECT_NOT_FOUND");
        }
        return p;
    }

    /** The project an asset is allocated to now, or null. */
    UUID openProjectOf(UUID assetId) {
        return cs.sql("SELECT project_id FROM con_allocation WHERE asset_id = :a AND released_on IS NULL AND deleted_at IS NULL")
                .param("a", assetId).scalar(UUID.class);
    }

    /**
     * The project an asset was on on {@code day}: the allocation that covers it (a release day belongs to the next
     * project, unless the asset came and went that same day); null when it was on none.
     */
    UUID projectOn(UUID assetId, LocalDate day) {
        return cs.sql("SELECT project_id FROM con_allocation WHERE asset_id = :a AND deleted_at IS NULL AND allocated_on <= :d"
                        + " AND (released_on IS NULL OR released_on > :d OR (released_on = :d AND allocated_on = :d))"
                        + " ORDER BY allocated_on DESC, created_at DESC LIMIT 1")
                .param("a", assetId).param("d", day).scalar(UUID.class);
    }

    static void requireOpen(Project p) {
        if (!ConRules.open(p.getStatus())) {
            throw new ApiError(HttpStatus.CONFLICT, "Project " + p.getCode() + " is closed.", "PROJECT_CLOSED");
        }
    }

    /** A site in reach; 404 {@code BRANCH_NOT_FOUND} otherwise. */
    UUID site(UUID branchId) {
        return branches.getReachable(branchId).getId();
    }

    record AllocFilter(List<UUID> ids, UUID projectId, UUID assetId, UUID branchId, String sector) {
    }

    /** Allocations of assets in reach, to projects in reach: open first, then newest; {@code days} and {@code cost} to today. */
    List<AllocationView> allocationRows(AllocFilter f) {
        Map<String, Object> p = new HashMap<>();
        String where = scope.scope(f.branchId(), f.sector(), p) + " AND " + scope.projectShown("pr", p);
        var q = cs.sql("""
                        SELECT x.id, x.project_id, pr.code, pr.name, x.asset_id, a.code, a.name, c.name, a.branch_id, b.name, x.allocated_on, x.released_on,
                               x.rate_per_day, pr.currency, x.note, x.release_note, x.version
                        FROM con_allocation x JOIN con_project pr ON pr.id = x.project_id JOIN asset a ON a.id = x.asset_id
                             JOIN asset_category c ON c.id = a.category_id JOIN branch b ON b.id = a.branch_id
                        WHERE x.organisation_id = :org AND x.deleted_at IS NULL""" + where
                        + (f.ids() == null ? "" : " AND x.id IN (:ids)")
                        + (f.projectId() == null ? "" : " AND x.project_id = :project")
                        + (f.assetId() == null ? "" : " AND x.asset_id = :asset")
                        + " ORDER BY (x.released_on IS NOT NULL), x.allocated_on DESC, a.code LIMIT " + MAX_ROWS)
                .param("org", CurrentUser.organisationId());
        p.forEach(q::param);
        if (f.ids() != null) q.param("ids", f.ids());
        if (f.projectId() != null) q.param("project", f.projectId());
        if (f.assetId() != null) q.param("asset", f.assetId());
        LocalDate today = AppTime.today();
        return q.list(r -> {
            LocalDate on = ConScope.date(r.get(10));
            LocalDate off = ConScope.date(r.get(11));
            BigDecimal rate = ConScope.decimal(r.get(12));
            long days = ConRules.allocationDays(on, off, today, null, null);
            return new AllocationView((UUID) r.get(0), (UUID) r.get(1), r.getString(2), r.getString(3), (UUID) r.get(4), r.getString(5), r.getString(6),
                    r.getString(7), (UUID) r.get(8), r.getString(9), on, off, rate, r.getString(13), days, ConRules.allocationCost(rate, days),
                    r.getString(14), r.getString(15), ((Number) r.get(16)).longValue());
        });
    }

    // ---- inside

    private Allocation allocateOne(Project p, UUID assetId, LocalDate on, BigDecimal rate, String note) {
        AssetLedger.AssetRef a = ledger.lockCurrent(assetId);
        if (!ConScope.SECTOR.equals(a.sectorCode())) {
            throw new ApiError(HttpStatus.CONFLICT, label(a) + " is not on the Construction register.", "ASSET_NOT_AVAILABLE");
        }
        if (a.status() != Asset.Status.IN_USE && a.status() != Asset.Status.IN_STORE) {
            throw new ApiError(HttpStatus.CONFLICT, label(a) + " is " + a.status().name().toLowerCase(Locale.ROOT).replace('_', ' ') + ".",
                    "ASSET_NOT_AVAILABLE");
        }
        UUID current = openProjectOf(a.id());
        if (current != null) {
            String code = cs.findById(Project.class, current).map(Project::getCode).orElse("another project");
            throw new ApiError(HttpStatus.CONFLICT, label(a) + " is allocated to " + code + ": release or transfer it.", "ASSET_ALLOCATED");
        }
        String unfit = statutory.unfit(a.id());
        if (unfit != null) throw new ApiError(HttpStatus.CONFLICT, label(a) + ": " + unfit, "NOT_FIT_FOR_USE");
        // an exit, a booking out or another record holding it: it is not put to work
        ledger.requireFree(List.of(a.id()), AssetHold.Purpose.CUSTODY, HOLD_KIND, null);
        // the first day it is free: its last release day (that day belongs to the next project), or the day after an
        // allocation that came and went the same day (that day was charged to it)
        LocalDate free = cs.sql("""
                        SELECT max(CASE WHEN released_on = allocated_on THEN released_on + 1 ELSE coalesce(released_on, allocated_on) END)
                        FROM con_allocation WHERE asset_id = :a AND deleted_at IS NULL""")
                .param("a", a.id()).list(r -> ConScope.date(r.get(0))).stream().filter(Objects::nonNull).findFirst().orElse(null);
        ConRules.notBefore(on, free, label(a) + " was on another project: it can be allocated from " + free + ".");
        Allocation x = new Allocation();
        x.setId(JavaUtils.genId());
        x.setOrganisationId(CurrentUser.organisationId());
        x.setProjectId(p.getId());
        x.setAssetId(a.id());
        x.setAllocatedOn(on);
        x.setRatePerDay(rate != null ? rate : internalRate(a.id()));
        x.setNote(note);
        cs.save(x);
        return x;
    }

    private void releaseOne(Allocation a, LocalDate on, String note) {
        if (a.getReleasedOn() != null) throw new ApiError(HttpStatus.CONFLICT, "This allocation is released already.", "ALLOCATION_RELEASED");
        ConRules.notBefore(on, a.getAllocatedOn(), "It cannot be released before it was allocated (" + a.getAllocatedOn() + ").");
        a.setReleasedOn(on);
        if (note != null) a.setReleaseNote(note);
        cs.save(a);
    }

    /** The asset's internal rate a day (its {@code internal_rate} field), when it is a valid amount. */
    private BigDecimal internalRate(UUID assetId) {
        String v = scope.attribute(assetId, "internal_rate");
        try {
            return v == null || v.isBlank() ? null : ConRules.amount(new BigDecimal(v.strip()));
        } catch (NumberFormatException | ApiError e) {
            return null;
        }
    }

    /** The allocation, its asset and its project in reach; 404 {@code ALLOCATION_NOT_FOUND} otherwise. */
    private Allocation allocationEntity(UUID id) {
        Allocation a = id == null ? null : cs.findById(Allocation.class, id).filter(x -> x.getDeletedAt() == null).orElse(null);
        if (a == null || allocationRows(new AllocFilter(List.of(id), null, null, null, null)).isEmpty()) {
            throw new ApiError(HttpStatus.NOT_FOUND, "Allocation not found", "ALLOCATION_NOT_FOUND");
        }
        return a;
    }

    private ProjectView view(UUID id) {
        return rowsOf(List.of(id)).getFirst();
    }

    private List<ProjectView> rows(List<UUID> only, String q, UUID branchId) {
        Map<String, Object> p = new HashMap<>();
        String where = scope.scopeOn("p.branch_id", "NULL", true, branchId, null, p);
        String like = q == null || q.isBlank() ? null : "%" + q.strip().toLowerCase(Locale.ROOT).replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        var query = cs.sql("""
                        SELECT p.id, p.code, p.name, p.client_name, p.site_manager, p.branch_id, b.name, p.status, p.starts_on, p.ends_on, p.closed_on,
                               p.plant_budget, p.currency, p.note, p.version,
                               (SELECT count(*) FROM con_allocation x WHERE x.project_id = p.id AND x.released_on IS NULL AND x.deleted_at IS NULL),
                               (SELECT count(*) FROM con_hire h WHERE h.project_id = p.id AND h.status = 'ON_HIRE' AND h.deleted_at IS NULL)
                        FROM con_project p JOIN branch b ON b.id = p.branch_id
                        WHERE p.organisation_id = :org AND p.deleted_at IS NULL""" + where
                        + (only == null ? "" : " AND p.id IN (:only)")
                        + (like == null ? "" : " AND (lower(p.code) LIKE :q OR lower(p.name) LIKE :q OR lower(coalesce(p.client_name, '')) LIKE :q)")
                        + " ORDER BY (p.status IN ('COMPLETED', 'CANCELLED')), p.code LIMIT " + MAX_ROWS)
                .param("org", CurrentUser.organisationId());
        p.forEach(query::param);
        if (only != null) query.param("only", only);
        if (like != null) query.param("q", like);
        List<Object[]> found = query.list(r -> new Object[]{(UUID) r.get(0), r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                (UUID) r.get(5), r.getString(6), Project.Status.valueOf(r.getString(7)), ConScope.date(r.get(8)), ConScope.date(r.get(9)),
                ConScope.date(r.get(10)), ConScope.decimal(r.get(11)), r.getString(12), r.getString(13), ((Number) r.get(15)).intValue(),
                ((Number) r.get(16)).intValue(), ((Number) r.get(14)).longValue()});
        Map<UUID, Map<String, BigDecimal>> spend = spend(found.stream().map(o -> (UUID) o[0]).toList(),
                found.stream().collect(HashMap::new, (m, o) -> m.put((UUID) o[0], (LocalDate) o[10]), HashMap::putAll));
        List<ProjectView> out = new ArrayList<>();
        for (Object[] o : found) {
            Map<String, BigDecimal> by = spend.getOrDefault((UUID) o[0], new TreeMap<>());
            String currency = (String) o[12];
            out.add(new ProjectView((UUID) o[0], (String) o[1], (String) o[2], (String) o[3], (String) o[4], (UUID) o[5], (String) o[6],
                    (Project.Status) o[7], (LocalDate) o[8], (LocalDate) o[9], (LocalDate) o[10], (BigDecimal) o[11], currency, (String) o[13],
                    (int) o[14], (int) o[15], by.getOrDefault(currency, BigDecimal.ZERO.setScale(2)), by, (long) o[16]));
        }
        return out;
    }

    /**
     * Each project's plant cost so far by currency: its allocations at their rate (in the project's currency) and its
     * hires pro rata (in theirs), to today or the day it closed.
     */
    private Map<UUID, Map<String, BigDecimal>> spend(List<UUID> ids, Map<UUID, LocalDate> closedOn) {
        Map<UUID, Map<String, BigDecimal>> out = new HashMap<>();
        if (ids.isEmpty()) return out;
        LocalDate today = AppTime.today();
        cs.sql("""
                        SELECT x.project_id, x.allocated_on, x.released_on, x.rate_per_day, p.currency FROM con_allocation x
                             JOIN con_project p ON p.id = x.project_id
                        WHERE x.project_id IN (:ids) AND x.deleted_at IS NULL AND x.rate_per_day IS NOT NULL""")
                .param("ids", ids).list(r -> {
                    UUID project = (UUID) r.get(0);
                    LocalDate end = closedOn.get(project) != null ? closedOn.get(project) : today;
                    long days = ConRules.allocationDays(ConScope.date(r.get(1)), ConScope.date(r.get(2)), today, null, end);
                    if (days > 0) {
                        out.computeIfAbsent(project, k -> new TreeMap<>())
                                .merge(r.getString(4), ConRules.allocationCost(ConScope.decimal(r.get(3)), days), BigDecimal::add);
                    }
                    return null;
                });
        cs.sql("""
                        SELECT h.project_id, h.on_hire_on, h.off_hired_on, h.rate, h.rate_unit, h.currency FROM con_hire h
                        WHERE h.project_id IN (:ids) AND h.deleted_at IS NULL""")
                .param("ids", ids).list(r -> {
                    UUID project = (UUID) r.get(0);
                    LocalDate end = closedOn.get(project) != null ? closedOn.get(project) : today;
                    long days = ConRules.daysIn(ConScope.date(r.get(1)), ConScope.date(r.get(2)), today, null, end);
                    if (days > 0) {
                        out.computeIfAbsent(project, k -> new TreeMap<>()).merge(r.getString(5),
                                ConRules.hireCost(ConScope.decimal(r.get(3)), PlantHire.RateUnit.valueOf(r.getString(4)), days), BigDecimal::add);
                    }
                    return null;
                });
        return out;
    }

    private List<ProjectView> rowsOf(List<UUID> ids) {
        return rows(ids, null, null);
    }

    private void requireNewCode(String code, UUID except) {
        Long n = cs.sql("SELECT count(*) FROM con_project WHERE organisation_id = :org AND deleted_at IS NULL AND lower(btrim(code)) = lower(btrim(:c))"
                        + " AND id <> :except")
                .param("org", CurrentUser.organisationId()).param("c", code).param("except", except == null ? new UUID(0, 0) : except).scalar(Long.class);
        if (n != null && n > 0) throw new ApiError(HttpStatus.CONFLICT, "Project " + code + " is recorded already.", "PROJECT_EXISTS");
    }

    private void lock(com.pointregister.entities.BaseModel e, long version) {
        cs.getEm().refresh(e, jakarta.persistence.LockModeType.PESSIMISTIC_WRITE);
        if (version != e.getVersion()) {
            throw new ApiError(HttpStatus.CONFLICT, "This was changed by someone else. Reload it and try again.", "VERSION_CONFLICT");
        }
    }

    static String label(AssetLedger.AssetRef a) {
        return a.code() != null ? a.code() : a.name();
    }

    /** An asset allocated to a project is held against leaving the register until it is released. */
    @Component
    static class Hold implements AssetHold {
        private final CrudService cs;
        private final ObjectProvider<SectorFeatures> features;

        Hold(CrudService cs, ObjectProvider<SectorFeatures> features) {
            this.cs = cs;
            this.features = features;
        }

        @Override
        public List<Held> holds(Collection<UUID> assetIds, Purpose purpose) {
            if (assetIds == null || assetIds.isEmpty() || purpose != Purpose.DISPOSE) return List.of();
            record Row(UUID asset, UUID allocation, String code, UUID org) {
            }
            List<Row> rows = cs.sql("""
                            SELECT x.asset_id, x.id, p.code, x.organisation_id
                            FROM con_allocation x JOIN con_project p ON p.id = x.project_id
                            WHERE x.asset_id IN (:ids) AND x.released_on IS NULL AND x.deleted_at IS NULL""")
                    .param("ids", List.copyOf(assetIds))
                    .list(r -> new Row((UUID) r.get(0), (UUID) r.get(1), r.getString(2), (UUID) r.get(3)));
            Map<UUID, Boolean> on = new HashMap<>();
            return rows.stream()
                    .filter(r -> on.computeIfAbsent(r.org(), o -> features.getObject().of(o).contains(FEATURE)))
                    .map(r -> new Held(r.asset(), HOLD_KIND, r.allocation(), r.code(), "It is allocated to project " + r.code() + ": release it first."))
                    .toList();
        }
    }
}
