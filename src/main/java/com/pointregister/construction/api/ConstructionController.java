package com.pointregister.construction.api;

import com.pointregister.construction.application.*;
import com.pointregister.construction.domain.Project;
import com.pointregister.construction.domain.StatutoryInspection;
import com.pointregister.factory.Pagination;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The Construction and Contracting pack: projects and the plant allocated to them (PROJECT_PLANT), plant hired in and
 * the idle plant to hire out (PLANT_HIRE), daily plant logs and utilisation (PLANT_LOGS), and statutory examinations
 * (STATUTORY_INSPECTIONS). Each answers 404 FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@RestController
@NullMarked
@Tag(name = "Construction")
public class ConstructionController {
    /** Set when a list stopped at its cap, as the other packs do. */
    static final String TRUNCATED = "X-Result-Truncated";
    private final ProjectService projects;
    private final HireService hires;
    private final LogService logs;
    private final StatutoryService statutory;

    public ConstructionController(ProjectService projects, HireService hires, LogService logs, StatutoryService statutory) {
        this.projects = projects;
        this.hires = hires;
        this.logs = logs;
        this.statutory = statutory;
    }

    // ---- projects

    @GetMapping("/construction/projects")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Projects, open ones first by code (?status=&q=&branchId=&sector=&page=&size=), with how many are in each status")
    public ResponseEntity<ApiResponse<ProjectService.ProjectList>> projects(@RequestParam(required = false) Project.@Nullable Status status,
                                                                           @RequestParam(required = false) @Nullable String q,
                                                                           @RequestParam(required = false) @Nullable UUID branchId,
                                                                           @RequestParam(required = false) @Nullable String sector,
                                                                           @RequestParam(defaultValue = "0") int page,
                                                                           @RequestParam(defaultValue = "25") int size) {
        ProjectService.ProjectList list = projects.list(status, q, branchId, sector, Pagination.pageRequest(page, size, 200));
        return truncated(list.truncated()).body(ApiResponse.success("Projects retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/construction/projects/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A project")
    public ResponseEntity<ApiResponse<ProjectService.ProjectView>> project(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Project retrieved successfully", HttpStatus.OK, projects.get(id)));
    }

    @PostMapping("/construction/projects")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Add a project {branchId (its site), code, name, clientName?, siteManager?, status? PLANNED|ACTIVE|ON_HOLD, startsOn, endsOn?, "
            + "plantBudget?, currency? (GHS), note?}")
    public ResponseEntity<ApiResponse<ProjectService.ProjectView>> createProject(@RequestBody ProjectService.ProjectIn request) {
        return new ResponseEntity<>(ApiResponse.success("Project added", HttpStatus.CREATED, projects.create(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/construction/projects/{id}")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Change an open project {version, branchId?, code?, name?, clientName?, siteManager?, status? PLANNED|ACTIVE|ON_HOLD, startsOn?, "
            + "endsOn?, plantBudget?, note?, clear? [clientName, siteManager, endsOn, plantBudget, note]}")
    public ResponseEntity<ApiResponse<ProjectService.ProjectView>> changeProject(@PathVariable UUID id, @RequestBody ProjectService.ProjectChangeIn request) {
        return ResponseEntity.ok(ApiResponse.success("Project updated", HttpStatus.OK, projects.change(id, request)));
    }

    @PostMapping("/construction/projects/{id}/close")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Complete or cancel a project {version, status COMPLETED|CANCELLED, closedOn?}, once its plant is released and its hires off hire")
    public ResponseEntity<ApiResponse<ProjectService.ProjectView>> closeProject(@PathVariable UUID id, @RequestBody ProjectService.CloseIn request) {
        return ResponseEntity.ok(ApiResponse.success("Project closed", HttpStatus.OK, projects.close(id, request)));
    }

    @PostMapping("/construction/projects/{id}/reopen")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Reopen a closed project {version}")
    public ResponseEntity<ApiResponse<ProjectService.ProjectView>> reopenProject(@PathVariable UUID id, @RequestBody ProjectService.VersionIn request) {
        return ResponseEntity.ok(ApiResponse.success("Project reopened", HttpStatus.OK, projects.reopen(id, request)));
    }

    @GetMapping("/construction/projects/{id}/register")
    @PreAuthorize("@access.can('REPORT_VIEW')")
    @Operation(summary = "A project's plant register and cost (?from=&to=, its own period by default): what was allocated and hired to it with days and "
            + "cost in the period, cost by currency, budget and what is left, logged hours")
    public ResponseEntity<ApiResponse<LogService.ProjectRegister>> register(@PathVariable UUID id,
                                                                           @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
                                                                           @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to) {
        return ResponseEntity.ok(ApiResponse.success("Register retrieved successfully", HttpStatus.OK, logs.register(id, from, to)));
    }

    // ---- allocations

    @GetMapping("/construction/allocations")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Plant allocated to projects, open first (?projectId=&assetId=&open=&branchId=&sector=&page=&size=), with days and cost to date")
    public ResponseEntity<ApiResponse<ProjectService.AllocationList>> allocations(@RequestParam(required = false) @Nullable UUID projectId,
                                                                                 @RequestParam(required = false) @Nullable UUID assetId,
                                                                                 @RequestParam(required = false) @Nullable Boolean open,
                                                                                 @RequestParam(required = false) @Nullable UUID branchId,
                                                                                 @RequestParam(required = false) @Nullable String sector,
                                                                                 @RequestParam(defaultValue = "0") int page,
                                                                                 @RequestParam(defaultValue = "25") int size) {
        ProjectService.AllocationList list = projects.allocations(projectId, assetId, open, branchId, sector, Pagination.pageRequest(page, size, 200));
        return truncated(list.truncated()).body(ApiResponse.success("Allocations retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/construction/allocations/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "An allocation")
    public ResponseEntity<ApiResponse<ProjectService.AllocationView>> allocation(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Allocation retrieved successfully", HttpStatus.OK, projects.allocation(id)));
    }

    @PostMapping("/construction/projects/{id}/allocations")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "Allocate assets to a project {assetIds, allocatedOn?, ratePerDay? (each asset's internal rate by default), note?}")
    public ResponseEntity<ApiResponse<List<ProjectService.AllocationView>>> allocate(@PathVariable UUID id, @RequestBody ProjectService.AllocateIn request) {
        return new ResponseEntity<>(ApiResponse.success("Allocated", HttpStatus.CREATED, projects.allocate(id, request)), HttpStatus.CREATED);
    }

    @PostMapping("/construction/allocations/{id}/release")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "Release an asset from its project {version, releasedOn?, note?}")
    public ResponseEntity<ApiResponse<ProjectService.AllocationView>> release(@PathVariable UUID id, @RequestBody ProjectService.ReleaseIn request) {
        return ResponseEntity.ok(ApiResponse.success("Released", HttpStatus.OK, projects.release(id, request)));
    }

    @PostMapping("/construction/allocations/{id}/transfer")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "Transfer an asset to another project {version, projectId, on?, ratePerDay?, note?}; the day is the new project's")
    public ResponseEntity<ApiResponse<ProjectService.AllocationView>> transfer(@PathVariable UUID id, @RequestBody ProjectService.TransferIn request) {
        return ResponseEntity.ok(ApiResponse.success("Transferred", HttpStatus.OK, projects.transfer(id, request)));
    }

    // ---- plant hire

    @GetMapping("/construction/hires")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Plant hired in, on hire first (?state=ON_HIRE|DUE_OFF|OVERDUE|OFF_HIRED&supplierId=&projectId=&q=&branchId=&sector=&page=&size=), "
            + "with how many are in each state and the cost of what is on hire by currency")
    public ResponseEntity<ApiResponse<HireService.HireList>> hires(@RequestParam(required = false) ConRules.@Nullable HireState state,
                                                                  @RequestParam(required = false) @Nullable UUID supplierId,
                                                                  @RequestParam(required = false) @Nullable UUID projectId,
                                                                  @RequestParam(required = false) @Nullable String q,
                                                                  @RequestParam(required = false) @Nullable UUID branchId,
                                                                  @RequestParam(required = false) @Nullable String sector,
                                                                  @RequestParam(defaultValue = "0") int page,
                                                                  @RequestParam(defaultValue = "25") int size) {
        HireService.HireList list = hires.list(state, supplierId, projectId, q, branchId, sector, Pagination.pageRequest(page, size, 200));
        return truncated(list.truncated()).body(ApiResponse.success("Hires retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/construction/suppliers")
    @PreAuthorize("@access.can('VENDOR_CONTRACT_MANAGE')")
    @Operation(summary = "The open third parties plant can be hired from, lessors first (?q=), at most 200: for the hire form")
    public ResponseEntity<ApiResponse<List<HireService.Supplier>>> suppliers(@RequestParam(required = false) @Nullable String q) {
        return ResponseEntity.ok(ApiResponse.success("Suppliers retrieved successfully", HttpStatus.OK, hires.suppliers(q)));
    }

    @GetMapping("/construction/hires/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A hire")
    public ResponseEntity<ApiResponse<HireService.HireView>> hire(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Hire retrieved successfully", HttpStatus.OK, hires.get(id)));
    }

    @PostMapping("/construction/hires")
    @PreAuthorize("@access.can('VENDOR_CONTRACT_MANAGE')")
    @Operation(summary = "Plant on hire from a supplier {supplierId, branchId? (the project's site by default), projectId?, description, plantType?, "
            + "supplierReference?, rate, rateUnit DAY|WEEK|MONTH, currency?, onHireOn, expectedOffHireOn?, note?}")
    public ResponseEntity<ApiResponse<HireService.HireView>> createHire(@RequestBody HireService.HireIn request) {
        return new ResponseEntity<>(ApiResponse.success("Hire recorded", HttpStatus.CREATED, hires.create(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/construction/hires/{id}")
    @PreAuthorize("@access.can('VENDOR_CONTRACT_MANAGE')")
    @Operation(summary = "Change a hire on hire {version, branchId?, projectId?, description?, plantType?, supplierReference?, rate?, rateUnit?, onHireOn?, "
            + "expectedOffHireOn?, note?, clear? [projectId, plantType, supplierReference, expectedOffHireOn, note]}")
    public ResponseEntity<ApiResponse<HireService.HireView>> changeHire(@PathVariable UUID id, @RequestBody HireService.HireChangeIn request) {
        return ResponseEntity.ok(ApiResponse.success("Hire updated", HttpStatus.OK, hires.change(id, request)));
    }

    @PostMapping("/construction/hires/{id}/off-hire")
    @PreAuthorize("@access.can('VENDOR_CONTRACT_MANAGE')")
    @Operation(summary = "Off hire {version, offHiredOn?, offHireReference?, note?}")
    public ResponseEntity<ApiResponse<HireService.HireView>> offHire(@PathVariable UUID id, @RequestBody HireService.OffHireIn request) {
        return ResponseEntity.ok(ApiResponse.success("Off hired", HttpStatus.OK, hires.offHire(id, request)));
    }

    @GetMapping("/construction/plant/idle")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Idle plant to hire out (?branchId=&sector=&days=14): not allocated, not out on a booking, no hours worked for that many days; "
            + "longest idle first, at most 200")
    public ResponseEntity<ApiResponse<List<HireService.IdlePlant>>> idle(@RequestParam(required = false) @Nullable UUID branchId,
                                                                        @RequestParam(required = false) @Nullable String sector,
                                                                        @RequestParam(required = false) @Nullable Integer days) {
        return ResponseEntity.ok(ApiResponse.success("Idle plant retrieved successfully", HttpStatus.OK, hires.idle(branchId, sector, days)));
    }

    // ---- plant logs

    @GetMapping("/construction/plant-logs")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Plant logs, newest first (?from=&to=&assetId=&hireId=&projectId=&branchId=&sector=&page=&size=), with their hours")
    public ResponseEntity<ApiResponse<LogService.LogList>> logs(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
                                                               @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to,
                                                               @RequestParam(required = false) @Nullable UUID assetId,
                                                               @RequestParam(required = false) @Nullable UUID hireId,
                                                               @RequestParam(required = false) @Nullable UUID projectId,
                                                               @RequestParam(required = false) @Nullable UUID branchId,
                                                               @RequestParam(required = false) @Nullable String sector,
                                                               @RequestParam(defaultValue = "0") int page,
                                                               @RequestParam(defaultValue = "50") int size) {
        LogService.LogList list = logs.list(from, to, assetId, hireId, projectId, branchId, sector, Pagination.pageRequest(page, size, 500));
        return truncated(list.truncated()).body(ApiResponse.success("Logs retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/construction/plant-logs/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A plant log")
    public ResponseEntity<ApiResponse<LogService.LogView>> log(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Log retrieved successfully", HttpStatus.OK, logs.get(id)));
    }

    @PostMapping("/construction/plant-logs")
    @PreAuthorize("@access.can('INSPECTION_PERFORM')")
    @Operation(summary = "A day's plant sheet {logDate, items [{assetId | hireId, projectId?, workedHours?, idleHours?, downHours?, operatorName?, "
            + "meterReading?, fuelLitres?, note?}]}; each machine once a day")
    public ResponseEntity<ApiResponse<List<LogService.LogView>>> createLogs(@RequestBody LogService.LogsIn request) {
        return new ResponseEntity<>(ApiResponse.success("Logged", HttpStatus.CREATED, logs.create(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/construction/plant-logs/{id}")
    @PreAuthorize("@access.can('INSPECTION_PERFORM')")
    @Operation(summary = "Correct a log {version, projectId?, workedHours?, idleHours?, downHours?, operatorName?, meterReading?, fuelLitres?, note?, "
            + "clear? [projectId, operatorName, meterReading, fuelLitres, note]}")
    public ResponseEntity<ApiResponse<LogService.LogView>> changeLog(@PathVariable UUID id, @RequestBody LogService.LogChangeIn request) {
        return ResponseEntity.ok(ApiResponse.success("Log updated", HttpStatus.OK, logs.change(id, request)));
    }

    @DeleteMapping("/construction/plant-logs/{id}")
    @PreAuthorize("@access.can('INSPECTION_PERFORM')")
    @Operation(summary = "Take away a day logged by mistake (?version=)")
    public ResponseEntity<ApiResponse<Void>> deleteLog(@PathVariable UUID id, @RequestParam(required = false) @Nullable Long version) {
        logs.delete(id, version);
        return ResponseEntity.ok(ApiResponse.success("Log removed", HttpStatus.OK, null));
    }

    @GetMapping("/construction/utilisation")
    @PreAuthorize("@access.can('REPORT_VIEW')")
    @Operation(summary = "Plant utilisation (?from=&to= (the last 30 days by default, a year at most)&groupBy=ASSET|PROJECT|CATEGORY&projectId=&branchId=&sector=): "
            + "hours worked, idle and broken down, utilisation and availability %")
    public ResponseEntity<ApiResponse<LogService.Utilisation>> utilisation(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
                                                                          @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to,
                                                                          @RequestParam(required = false) LogService.@Nullable GroupBy groupBy,
                                                                          @RequestParam(required = false) @Nullable UUID projectId,
                                                                          @RequestParam(required = false) @Nullable UUID branchId,
                                                                          @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Utilisation retrieved successfully", HttpStatus.OK,
                logs.utilisation(from, to, groupBy, projectId, branchId, sector)));
    }

    // ---- statutory inspections

    @GetMapping("/construction/statutory")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Statutory examinations, the latest of each kind per asset (all=true: every record), soonest due first "
            + "(?kind=&state=VALID|DUE_SOON|OVERDUE|FAILED&assetId=&all=&q=&branchId=&sector=&page=&size=), with the latest by state")
    public ResponseEntity<ApiResponse<StatutoryService.StatutoryList>> statutory(@RequestParam(required = false) StatutoryInspection.@Nullable Kind kind,
                                                                                @RequestParam(required = false) ConRules.@Nullable StatutoryState state,
                                                                                @RequestParam(required = false) @Nullable UUID assetId,
                                                                                @RequestParam(defaultValue = "false") boolean all,
                                                                                @RequestParam(required = false) @Nullable String q,
                                                                                @RequestParam(required = false) @Nullable UUID branchId,
                                                                                @RequestParam(required = false) @Nullable String sector,
                                                                                @RequestParam(defaultValue = "0") int page,
                                                                                @RequestParam(defaultValue = "25") int size) {
        StatutoryService.StatutoryList list = statutory.list(kind, state, assetId, all, q, branchId, sector, Pagination.pageRequest(page, size, 200));
        return truncated(list.truncated()).body(ApiResponse.success("Inspections retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/construction/statutory/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A statutory examination")
    public ResponseEntity<ApiResponse<StatutoryService.StatutoryView>> statutoryOne(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Inspection retrieved successfully", HttpStatus.OK, statutory.get(id)));
    }

    @PostMapping("/construction/statutory")
    @PreAuthorize("@access.can('INSPECTION_PERFORM')")
    @Operation(summary = "Record an examination {assetId, kind THOROUGH_EXAMINATION|SCAFFOLD_INSPECTION|PRESSURE_TEST|ELECTRICAL_TEST|OTHER, inspectedOn, "
            + "nextDueOn? (12 months, 7 days, 12 months, 3 months by kind; needed for OTHER), result PASS|PASS_WITH_DEFECTS|FAIL, inspectorName, "
            + "inspectionBody?, certificateNumber?, defects? (needed unless PASS), note?}")
    public ResponseEntity<ApiResponse<StatutoryService.StatutoryView>> recordStatutory(@RequestBody StatutoryService.StatutoryIn request) {
        return new ResponseEntity<>(ApiResponse.success("Inspection recorded", HttpStatus.CREATED, statutory.record(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/construction/statutory/{id}")
    @PreAuthorize("@access.can('INSPECTION_PERFORM')")
    @Operation(summary = "Correct an examination {version, nextDueOn?, result?, inspectorName?, inspectionBody?, certificateNumber?, defects?, note?, "
            + "clear? [inspectionBody, certificateNumber, note]}")
    public ResponseEntity<ApiResponse<StatutoryService.StatutoryView>> changeStatutory(@PathVariable UUID id,
                                                                                      @RequestBody StatutoryService.StatutoryChangeIn request) {
        return ResponseEntity.ok(ApiResponse.success("Inspection updated", HttpStatus.OK, statutory.change(id, request)));
    }

    private static ResponseEntity.BodyBuilder truncated(boolean cut) {
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        if (cut) ok.header(TRUNCATED, "true");
        return ok;
    }
}
