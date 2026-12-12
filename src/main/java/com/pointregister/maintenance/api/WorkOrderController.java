package com.pointregister.maintenance.api;

import com.pointregister.factory.Pagination;
import com.pointregister.factory.SyncCursor;
import com.pointregister.maintenance.application.WorkOrderService;
import com.pointregister.maintenance.domain.WorkOrder;
import com.pointregister.media.application.MediaService;
import com.pointregister.records.PagedResult;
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

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** Work orders: the list, creating, the lifecycle, the checklist and the evidence. */
@RestController
@NullMarked
@Tag(name = "Maintenance")
public class WorkOrderController {
    private static final int MAX_PAGE_SIZE = 100;

    private final WorkOrderService workOrders;

    public WorkOrderController(WorkOrderService workOrders) {
        this.workOrders = workOrders;
    }

    @GetMapping("/work-orders")
    @PreAuthorize("@access.can('MAINTENANCE_VIEW')")
    @Operation(summary = "Work orders in reach, newest first (?status=&type=&priority=&assigneeId=&vendorId=&assetId=&overdue=&open="
            + "&mine=&branchId=&sector=&page=&size=); a Technician sees those assigned to them. " + SyncCursor.DOC)
    public ResponseEntity<ApiResponse<PagedResult<WorkOrderService.WorkOrderView>>> list(
            @RequestParam(required = false) WorkOrder.@Nullable Status status, @RequestParam(required = false) WorkOrder.@Nullable Type type,
            @RequestParam(required = false) WorkOrder.@Nullable Priority priority, @RequestParam(required = false) @Nullable UUID assigneeId,
            @RequestParam(required = false) @Nullable UUID vendorId, @RequestParam(required = false) @Nullable UUID assetId,
            @RequestParam(required = false) @Nullable Boolean overdue, @RequestParam(required = false) @Nullable Boolean open,
            @RequestParam(required = false) @Nullable Boolean mine, @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @Nullable String sector,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "25") int size,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) @Nullable OffsetDateTime updatedSince,
            @RequestParam(required = false) @Nullable String cursor) {
        SyncCursor.Window window = SyncCursor.Window.of(updatedSince, cursor);
        WorkOrderService.Filter f = new WorkOrderService.Filter(status, type, priority, assigneeId, vendorId, assetId, overdue, branchId, sector,
                mine, open);
        return ResponseEntity.ok(ApiResponse.success("Work orders retrieved successfully", HttpStatus.OK,
                workOrders.list(f, Pagination.pageRequest(window != null ? 0 : page, size, MAX_PAGE_SIZE), window)));
    }

    @PostMapping("/work-orders")
    @PreAuthorize("@access.can('WORK_ORDER_CREATE')")
    @Operation(summary = "A corrective, inspection, calibration or emergency work order (preventive ones come from plans)")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> create(@RequestBody WorkOrderService.NewWorkOrder request) {
        return new ResponseEntity<>(ApiResponse.success("Work order created", HttpStatus.CREATED, workOrders.create(request)), HttpStatus.CREATED);
    }

    @GetMapping("/work-orders/{id}")
    @PreAuthorize("@access.can('MAINTENANCE_VIEW')")
    @Operation(summary = "The work order with its checklist, timeline, approval steps and downtime")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> get(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Work order retrieved successfully", HttpStatus.OK, workOrders.get(id)));
    }

    @PatchMapping("/work-orders/{id}")
    @PreAuthorize("@access.can('WORK_ORDER_CREATE')")
    @Operation(summary = "Title, description, priority, estimate (before the work starts), out of service, improvement")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> update(@PathVariable UUID id,
                                                                               @RequestBody WorkOrderService.WorkOrderChange request) {
        return ResponseEntity.ok(ApiResponse.success("Work order updated", HttpStatus.OK, workOrders.update(id, request)));
    }

    @PostMapping("/work-orders/{id}/submit-approval")
    @PreAuthorize("@access.can('WORK_ORDER_CREATE')")
    @Operation(summary = "Send the estimate through the approval levels (approved at once when none applies)")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> submitApproval(@PathVariable UUID id,
                                                                                       @RequestBody WorkOrderService.Step request) {
        return ResponseEntity.ok(ApiResponse.success("Sent for approval", HttpStatus.OK, workOrders.submitApproval(id, request)));
    }

    @PostMapping("/work-orders/{id}/approve")
    @PreAuthorize("@access.can('WORK_ORDER_APPROVE')")
    @Operation(summary = "Approve the current level")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> approve(@PathVariable UUID id, @RequestBody WorkOrderService.Step request) {
        return ResponseEntity.ok(ApiResponse.success("Approved", HttpStatus.OK, workOrders.decide(id, request, true)));
    }

    @PostMapping("/work-orders/{id}/reject")
    @PreAuthorize("@access.can('WORK_ORDER_APPROVE')")
    @Operation(summary = "Reject, with the reason: the work order ends")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> reject(@PathVariable UUID id, @RequestBody WorkOrderService.Step request) {
        return ResponseEntity.ok(ApiResponse.success("Rejected", HttpStatus.OK, workOrders.decide(id, request, false)));
    }

    @PostMapping("/work-orders/{id}/assign")
    @PreAuthorize("@access.can('WORK_ORDER_ASSIGN')")
    @Operation(summary = "Assign to a technician or a vendor (off-site opens a movement With third party); the service-level clock starts")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> assign(@PathVariable UUID id,
                                                                               @RequestBody WorkOrderService.Assignment request) {
        return ResponseEntity.ok(ApiResponse.success("Work order assigned", HttpStatus.OK, workOrders.assign(id, request)));
    }

    @PostMapping("/work-orders/{id}/start")
    @PreAuthorize("@access.can('WORK_ORDER_EXECUTE')")
    @Operation(summary = "Start the work (Repair started)")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> start(@PathVariable UUID id, @RequestBody WorkOrderService.Step request) {
        return ResponseEntity.ok(ApiResponse.success("Work started", HttpStatus.OK, workOrders.start(id, request)));
    }

    @PostMapping("/work-orders/{id}/hold")
    @PreAuthorize("@access.can('WORK_ORDER_EXECUTE')")
    @Operation(summary = "Put on hold, with the reason (parts, vendor, access, extra approval)")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> hold(@PathVariable UUID id, @RequestBody WorkOrderService.Hold request) {
        return ResponseEntity.ok(ApiResponse.success("Work on hold", HttpStatus.OK, workOrders.hold(id, request)));
    }

    @PostMapping("/work-orders/{id}/resume")
    @PreAuthorize("@access.can('WORK_ORDER_EXECUTE')")
    @Operation(summary = "Resume work on hold")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> resume(@PathVariable UUID id, @RequestBody WorkOrderService.Step request) {
        return ResponseEntity.ok(ApiResponse.success("Work resumed", HttpStatus.OK, workOrders.resume(id, request)));
    }

    @PutMapping("/work-orders/{id}/tasks")
    @PreAuthorize("@access.can('WORK_ORDER_EXECUTE')")
    @Operation(summary = "Checklist results (pass, fail, n/a; a value for measured tasks)")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> tasks(@PathVariable UUID id,
                                                                              @RequestBody WorkOrderService.TaskResults request) {
        return ResponseEntity.ok(ApiResponse.success("Checklist saved", HttpStatus.OK, workOrders.tasks(id, request)));
    }

    @PostMapping("/work-orders/{id}/complete")
    @PreAuthorize("@access.can('WORK_ORDER_EXECUTE')")
    @Operation(summary = "Complete: the condition after the work; the asset back in service unless beyond repair")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> complete(@PathVariable UUID id,
                                                                                 @RequestBody WorkOrderService.Completion request) {
        return ResponseEntity.ok(ApiResponse.success("Work completed", HttpStatus.OK, workOrders.complete(id, request)));
    }

    @PostMapping("/work-orders/{id}/reopen")
    @PreAuthorize("@access.can('WORK_ORDER_CLOSE')")
    @Operation(summary = "Reopen completed work, with the reason")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> reopen(@PathVariable UUID id, @RequestBody WorkOrderService.Step request) {
        return ResponseEntity.ok(ApiResponse.success("Work reopened", HttpStatus.OK, workOrders.reopen(id, request)));
    }

    @PostMapping("/work-orders/{id}/close")
    @PreAuthorize("@access.can('WORK_ORDER_CLOSE')")
    @Operation(summary = "Close (verified); the costs are locked")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> close(@PathVariable UUID id, @RequestBody WorkOrderService.Step request) {
        return ResponseEntity.ok(ApiResponse.success("Work order closed", HttpStatus.OK, workOrders.close(id, request)));
    }

    @PostMapping("/work-orders/{id}/cancel")
    @PreAuthorize("@access.can('WORK_ORDER_CREATE') or @access.can('WORK_ORDER_ASSIGN')")
    @Operation(summary = "Cancel work not started, with the reason")
    public ResponseEntity<ApiResponse<WorkOrderService.WorkOrderDetail>> cancel(@PathVariable UUID id,
                                                                               @RequestBody WorkOrderService.Cancellation request) {
        return ResponseEntity.ok(ApiResponse.success("Work order cancelled", HttpStatus.OK, workOrders.cancel(id, request)));
    }

    @GetMapping("/work-orders/{id}/assignees")
    @PreAuthorize("@access.can('WORK_ORDER_ASSIGN')")
    @Operation(summary = "The members this work order may be assigned to (they carry out work orders and reach its branch and sector)")
    public ResponseEntity<ApiResponse<List<WorkOrderService.Assignee>>> assignees(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Members retrieved successfully", HttpStatus.OK, workOrders.assignees(id)));
    }

    @GetMapping("/maintenance/assignees")
    @PreAuthorize("@access.can('WORK_ORDER_ASSIGN') or @access.can('MAINTENANCE_PLAN_MANAGE')")
    @Operation(summary = "Who may carry out work at a branch (?branchId=&sector=), e.g. for a plan's default assignee")
    public ResponseEntity<ApiResponse<List<WorkOrderService.Assignee>>> assigneesAt(@RequestParam(required = false) @Nullable UUID branchId,
                                                                                  @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Members retrieved successfully", HttpStatus.OK, workOrders.assignees(branchId, sector)));
    }

    @GetMapping("/work-orders/{id}/steps")
    @PreAuthorize("@access.can('MAINTENANCE_VIEW')")
    @Operation(summary = "The timeline, oldest first")
    public ResponseEntity<ApiResponse<List<WorkOrderService.StepView>>> steps(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Timeline retrieved successfully", HttpStatus.OK, workOrders.steps(id)));
    }

    @GetMapping("/work-orders/{id}/media")
    @PreAuthorize("@access.can('MAINTENANCE_VIEW')")
    @Operation(summary = "The evidence on the work order")
    public ResponseEntity<ApiResponse<List<MediaService.MediaView>>> media(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Files retrieved successfully", HttpStatus.OK, workOrders.files(id)));
    }

    @PostMapping("/work-orders/{id}/media")
    @PreAuthorize("@access.can('WORK_ORDER_EXECUTE') or @access.can('WORK_ORDER_CREATE')")
    @Operation(summary = "Attach uploaded files as evidence (locked once attached)")
    public ResponseEntity<ApiResponse<List<MediaService.MediaView>>> attach(@PathVariable UUID id,
                                                                           @RequestBody WorkOrderService.Evidence request) {
        return ResponseEntity.ok(ApiResponse.success("Files attached", HttpStatus.OK, workOrders.attach(id, request)));
    }
}
