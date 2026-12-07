package com.pointregister.agriculture.api;

import com.pointregister.agriculture.application.AgricultureService;
import com.pointregister.agriculture.domain.Season;
import com.pointregister.agriculture.domain.SeasonTask;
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
 * The Agriculture pack's own features: seasonal plans and their work calendar (SEASONAL_PLANS) and shared equipment
 * (SHARED_EQUIPMENT). Its biological assets are under {@code /biological-groups} (BIOLOGICAL_ASSETS). Each answers 404
 * FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@RestController
@NullMarked
@Tag(name = "Agriculture")
public class AgricultureController {
    private final AgricultureService agri;

    public AgricultureController(AgricultureService agri) {
        this.agri = agri;
    }

    @GetMapping("/agriculture/seasons")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The fields' seasons (?status=PLANNED|PLANTED|HARVESTED|ABANDONED&year=&fieldId=&branchId=): each with its tasks, "
            + "yields a hectare and flags (LATE_PLANTING, HARVEST_DUE, HARVEST_OVERDUE, TASK_OVERDUE); the hectares, tonnes and counts")
    public ResponseEntity<ApiResponse<AgricultureService.Seasons>> seasons(@RequestParam(required = false) Season.@Nullable Status status,
                                                                          @RequestParam(required = false) @Nullable Integer year,
                                                                          @RequestParam(required = false) @Nullable UUID fieldId,
                                                                          @RequestParam(required = false) @Nullable UUID branchId) {
        return ResponseEntity.ok(ApiResponse.success("Seasons retrieved successfully", HttpStatus.OK, agri.seasons(status, year, fieldId, branchId)));
    }

    @GetMapping("/agriculture/seasons/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A season with its tasks")
    public ResponseEntity<ApiResponse<AgricultureService.SeasonView>> season(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Season retrieved successfully", HttpStatus.OK, agri.season(id)));
    }

    @PostMapping("/agriculture/seasons")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "A field's season {fieldId, name, plantOn, harvestOn, crop? (default the field's), areaHectares? (default the field's), "
            + "expectedYieldT?, note?}")
    public ResponseEntity<ApiResponse<AgricultureService.SeasonView>> createSeason(@RequestBody AgricultureService.SeasonIn request) {
        return new ResponseEntity<>(ApiResponse.success("Season planned", HttpStatus.CREATED, agri.createSeason(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/agriculture/seasons/{id}")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Change a season {version, status? (PLANTED, HARVESTED with actualYieldT, ABANDONED), plantOn?, harvestOn?, plantedOn?, "
            + "harvestedOn?, expectedYieldT?, actualYieldT?, note?}")
    public ResponseEntity<ApiResponse<AgricultureService.SeasonView>> updateSeason(@PathVariable UUID id, @RequestBody AgricultureService.SeasonChange request) {
        return ResponseEntity.ok(ApiResponse.success("Season saved", HttpStatus.OK, agri.updateSeason(id, request)));
    }

    @PostMapping("/agriculture/seasons/{id}/tasks")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "A task of the season {task LAND_PREPARATION|PLOUGHING|PLANTING|FERTILISING|SPRAYING|WEEDING|IRRIGATION|HARVEST|OTHER, "
            + "plannedOn, days?, machineId? (booked on the calendar; needs BOOKING_MANAGE), partner? and ratePerDay? (the machine lent), note?}")
    public ResponseEntity<ApiResponse<AgricultureService.SeasonView>> addTask(@PathVariable UUID id, @RequestBody AgricultureService.TaskIn request) {
        return new ResponseEntity<>(ApiResponse.success("Task added", HttpStatus.CREATED, agri.addTask(id, request)), HttpStatus.CREATED);
    }

    @PatchMapping("/agriculture/tasks/{id}")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "A task done {version, status DONE, doneOn?, hours? (on the machine's engine hours)} or cancelled {version, status CANCELLED} "
            + "(its booking cancelled), or its note")
    public ResponseEntity<ApiResponse<AgricultureService.TaskView>> updateTask(@PathVariable UUID id, @RequestBody AgricultureService.TaskChange request) {
        return ResponseEntity.ok(ApiResponse.success("Task saved", HttpStatus.OK, agri.updateTask(id, request)));
    }

    @GetMapping("/agriculture/tasks")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The work calendar (?from=&to= (default a week ago to six weeks on), status=&machineId=&branchId=): the tasks in those days")
    public ResponseEntity<ApiResponse<List<AgricultureService.TaskView>>> tasks(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to,
            @RequestParam(required = false) SeasonTask.@Nullable Status status, @RequestParam(required = false) @Nullable UUID machineId,
            @RequestParam(required = false) @Nullable UUID branchId) {
        return ResponseEntity.ok(ApiResponse.success("Tasks retrieved successfully", HttpStatus.OK, agri.tasks(from, to, status, machineId, branchId)));
    }

    @GetMapping("/agriculture/equipment")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Shared machines and pumps (?from=&to= (default 60 days ago, 90 days), branchId=): shared with, engine hours, bookings, "
            + "days booked and their share, the next use, and each partner's use and charges")
    public ResponseEntity<ApiResponse<AgricultureService.Equipment>> equipment(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to,
            @RequestParam(required = false) @Nullable UUID branchId) {
        return ResponseEntity.ok(ApiResponse.success("Equipment retrieved successfully", HttpStatus.OK, agri.equipment(from, to, branchId)));
    }
}
