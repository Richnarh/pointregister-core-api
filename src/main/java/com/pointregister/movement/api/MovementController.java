package com.pointregister.movement.api;

import com.pointregister.factory.Pagination;
import com.pointregister.factory.SyncCursor;
import com.pointregister.media.application.MediaService;
import com.pointregister.movement.application.*;
import com.pointregister.movement.application.MovementService.*;
import com.pointregister.movement.domain.Movement;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * Movements of assets: within a branch, between branches, to and from third parties, and out for disposal. Each
 * step has its own permission; every movement is seen by the branches at both ends (others get 404).
 */
@RestController
@NullMarked
@Tag(name = "Movements")
@RequestMapping("/movements")
public class MovementController {
    private static final int MAX_PAGE_SIZE = 100;

    private final MovementService movements;
    private final MovementOverview overview;
    private final MovementDocuments documents;
    private final MovementSettings settings;

    public MovementController(MovementService movements, MovementOverview overview, MovementDocuments documents,
                              MovementSettings settings) {
        this.movements = movements;
        this.overview = overview;
        this.documents = documents;
        this.settings = settings;
    }

    // ---- reading

    @GetMapping
    @PreAuthorize("@access.can('MOVEMENT_VIEW')")
    @Operation(summary = "A page of movements (open ones unless status or includeClosed); filters: type, status, branchId "
            + "with direction INCOMING or OUTGOING, thirdPartyId, overdue, withExceptions, requestedFrom/To, valueMin/Max, "
            + "categoryId, q (number, reference or waybill), sector (carrying an asset of that sector); sort requestedAt, number, "
            + "expectedOn, totalValue or status. " + SyncCursor.DOC + "; with updatedSince, closed movements are listed too "
            + "unless status is sent")
    public ResponseEntity<ApiResponse<PagedResult<MovementSummaryView>>> list(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            @RequestParam(required = false) @Nullable String sort,
            @RequestParam(defaultValue = "true") boolean descending,
            @RequestParam(required = false) @Nullable List<Movement.Type> type,
            @RequestParam(required = false) @Nullable List<Movement.Status> status,
            @RequestParam(required = false) @Nullable Boolean includeClosed,
            @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) MovementFilter.@Nullable Direction direction,
            @RequestParam(required = false) @Nullable UUID thirdPartyId,
            @RequestParam(required = false) @Nullable Boolean overdue,
            @RequestParam(required = false) @Nullable Boolean withExceptions,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate requestedFrom,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate requestedTo,
            @RequestParam(required = false) @Nullable BigDecimal valueMin,
            @RequestParam(required = false) @Nullable BigDecimal valueMax,
            @RequestParam(required = false) @Nullable UUID categoryId,
            @RequestParam(required = false) @Nullable String q,
            @RequestParam(required = false) @Nullable String sector,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) @Nullable OffsetDateTime updatedSince,
            @RequestParam(required = false) @Nullable String cursor) {
        SyncCursor.Window window = SyncCursor.Window.of(updatedSince, cursor);
        MovementFilter filter = new MovementFilter(type, status, includeClosed, branchId, direction, thirdPartyId, overdue,
                withExceptions, requestedFrom, requestedTo, valueMin, valueMax, categoryId, q, sector);
        return ResponseEntity.ok(ApiResponse.success("Movements retrieved successfully", HttpStatus.OK,
                movements.list(filter, Pagination.pageRequest(window != null ? 0 : page, size, MAX_PAGE_SIZE), sort, descending, window)));
    }

    @GetMapping("/{id}")
    @PreAuthorize("@access.can('MOVEMENT_VIEW')")
    @Operation(summary = "One movement with its assets and timeline")
    public ResponseEntity<ApiResponse<MovementView>> get(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Movement retrieved successfully", HttpStatus.OK, movements.get(id)));
    }

    @GetMapping("/summary")
    @PreAuthorize("@access.can('MOVEMENT_VIEW')")
    @Operation(summary = "The movements overview: the organisation's (level=organisation) or one branch's with the branches "
            + "below it (level=branch&branchId=), now or asAt a past date")
    public ResponseEntity<ApiResponse<MovementOverview.Overview>> summary(
            @RequestParam(defaultValue = "organisation") String level,
            @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate asAt,
            @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Movements overview retrieved successfully", HttpStatus.OK,
                overview.overview(level, branchId, asAt, sector)));
    }

    @GetMapping("/destinations")
    @PreAuthorize("@access.can('MOVEMENT_CREATE')")
    @Operation(summary = "The organisation's open branches a movement may go to (any branch, not only those you reach)")
    public ResponseEntity<ApiResponse<List<Destination>>> destinations() {
        return ResponseEntity.ok(ApiResponse.success("Destinations retrieved successfully", HttpStatus.OK, movements.destinations()));
    }

    @GetMapping("/exceptions")
    @PreAuthorize("@access.can('MOVEMENT_VIEW')")
    @Operation(summary = "Differences found on receipt (short or damaged) not yet resolved, oldest first (?branchId=)")
    public ResponseEntity<ApiResponse<PagedResult<MovementOverview.ExceptionView>>> exceptions(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size,
            @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Exceptions retrieved successfully", HttpStatus.OK,
                overview.exceptions(branchId, sector, Pagination.pageRequest(page, size, MAX_PAGE_SIZE))));
    }

    // ---- requesting and the steps

    @PostMapping
    @PreAuthorize("@access.can('MOVEMENT_CREATE')")
    @Operation(summary = "Request a movement (approved at once unless the approval rules ask for it)")
    public ResponseEntity<ApiResponse<MovementView>> create(@RequestBody NewMovement request) {
        return new ResponseEntity<>(ApiResponse.success("Movement requested", HttpStatus.CREATED, movements.create(request)),
                HttpStatus.CREATED);
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize("@access.can('MOVEMENT_APPROVE')")
    @Operation(summary = "Approve a requested movement")
    public ResponseEntity<ApiResponse<MovementView>> approve(@PathVariable UUID id, @RequestBody Step request) {
        return ResponseEntity.ok(ApiResponse.success("Movement approved", HttpStatus.OK, movements.approve(id, request)));
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("@access.can('MOVEMENT_APPROVE')")
    @Operation(summary = "Reject a requested movement (a note says why); it is cancelled and its assets released")
    public ResponseEntity<ApiResponse<MovementView>> reject(@PathVariable UUID id, @RequestBody Step request) {
        return ResponseEntity.ok(ApiResponse.success("Movement rejected", HttpStatus.OK, movements.reject(id, request)));
    }

    @PostMapping("/{id}/dispatch")
    @PreAuthorize("@access.can('MOVEMENT_DISPATCH')")
    @Operation(summary = "Scan the assets out (every one, or dropUnscanned to leave the rest behind)")
    public ResponseEntity<ApiResponse<MovementView>> dispatch(@PathVariable UUID id, @RequestBody Dispatch request) {
        return ResponseEntity.ok(ApiResponse.success("Movement dispatched", HttpStatus.OK, movements.dispatch(id, request)));
    }

    @PostMapping("/{id}/receive")
    @PreAuthorize("@access.can('MOVEMENT_RECEIVE')")
    @Operation(summary = "Scan assets in at the destination, or back from the third party (damaged ones flagged)")
    public ResponseEntity<ApiResponse<MovementView>> receive(@PathVariable UUID id, @RequestBody Receipt request) {
        return ResponseEntity.ok(ApiResponse.success("Assets received", HttpStatus.OK, movements.receive(id, request)));
    }

    @PostMapping("/{id}/report-difference")
    @PreAuthorize("@access.can('MOVEMENT_RECEIVE')")
    @Operation(summary = "Report assets short (not arrived: they become Missing) or damaged on receipt")
    public ResponseEntity<ApiResponse<MovementView>> reportDifference(@PathVariable UUID id, @RequestBody Differences request) {
        return ResponseEntity.ok(ApiResponse.success("Differences recorded", HttpStatus.OK, movements.reportDifferences(id, request)));
    }

    @PostMapping("/{id}/items/{itemId}/resolve")
    @PreAuthorize("@access.can('MOVEMENT_APPROVE')")
    @Operation(summary = "Resolve a difference: FOUND, REPAIRED, CLAIMED or WRITTEN_OFF")
    public ResponseEntity<ApiResponse<MovementView>> resolve(@PathVariable UUID id, @PathVariable UUID itemId,
                                                             @RequestBody Resolve request) {
        return ResponseEntity.ok(ApiResponse.success("Difference resolved", HttpStatus.OK, movements.resolve(id, itemId, request)));
    }

    @PostMapping("/{id}/extend")
    @PreAuthorize("@access.can('MOVEMENT_CREATE')")
    @Operation(summary = "Move the expected date (arrival or return) later")
    public ResponseEntity<ApiResponse<MovementView>> extend(@PathVariable UUID id, @RequestBody Extend request) {
        return ResponseEntity.ok(ApiResponse.success("Expected date changed", HttpStatus.OK, movements.extend(id, request)));
    }

    @PostMapping("/{id}/recall")
    @PreAuthorize("@access.can('MOVEMENT_CREATE')")
    @Operation(summary = "Recall assets from the third party before the expected date")
    public ResponseEntity<ApiResponse<MovementView>> recall(@PathVariable UUID id, @RequestBody Step request) {
        return ResponseEntity.ok(ApiResponse.success("Recall recorded", HttpStatus.OK, movements.recall(id, request)));
    }

    @PostMapping("/{id}/complete")
    @PreAuthorize("@access.can('MOVEMENT_RECEIVE')")
    @Operation(summary = "Close a received movement whose differences are resolved, or a disposal whose assets have left the register")
    public ResponseEntity<ApiResponse<MovementView>> complete(@PathVariable UUID id, @RequestBody Step request) {
        return ResponseEntity.ok(ApiResponse.success("Movement completed", HttpStatus.OK, movements.complete(id, request)));
    }

    @PostMapping("/{id}/cancel")
    @PreAuthorize("@access.can('MOVEMENT_CREATE')")
    @Operation(summary = "Cancel a movement not yet dispatched (its assets are released)")
    public ResponseEntity<ApiResponse<MovementView>> cancel(@PathVariable UUID id, @RequestBody Cancel request) {
        return ResponseEntity.ok(ApiResponse.success("Movement cancelled", HttpStatus.OK, movements.cancel(id, request)));
    }

    // ---- evidence

    @GetMapping("/{id}/media")
    @PreAuthorize("@access.can('MOVEMENT_VIEW')")
    @Operation(summary = "The waybill, photos, signed hand-over and receipts attached to the movement")
    public ResponseEntity<ApiResponse<List<MediaService.MediaView>>> media(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Media retrieved successfully", HttpStatus.OK, documents.media(id)));
    }

    @PostMapping("/{id}/media")
    @PreAuthorize("@access.can('MOVEMENT_CREATE') or @access.can('MOVEMENT_DISPATCH') or @access.can('MOVEMENT_RECEIVE')")
    @Operation(summary = "Attach an uploaded file (POST /media first) to the movement: {mediaId}")
    public ResponseEntity<ApiResponse<MediaService.MediaView>> attach(@PathVariable UUID id, @RequestBody MediaRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Media attached", HttpStatus.OK, documents.attach(id, request.mediaId())));
    }

    public record MediaRequest(@Nullable UUID mediaId) {
    }

    @GetMapping(value = "/{id}/gate-pass", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize("@access.can('MOVEMENT_VIEW')")
    @Operation(summary = "The gate pass (PDF): the assets leaving and a QR code security scans to check the movement")
    public ResponseEntity<byte[]> gatePass(@PathVariable UUID id, @RequestParam(required = false) @Nullable String disposition) {
        return pdf(documents.gatePass(id), disposition);
    }

    @GetMapping(value = "/{id}/transfer-note", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize("@access.can('MOVEMENT_VIEW')")
    @Operation(summary = "The transfer note (PDF): the movement, its assets with condition out and in, and signature lines")
    public ResponseEntity<byte[]> transferNote(@PathVariable UUID id, @RequestParam(required = false) @Nullable String disposition) {
        return pdf(documents.transferNote(id), disposition);
    }

    /** Downloaded by default; {@code disposition=inline} shows it in a preview pane. */
    private static ResponseEntity<byte[]> pdf(MovementDocuments.Pdf pdf, @Nullable String disposition) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_PDF);
        headers.setContentDisposition(("inline".equalsIgnoreCase(disposition) ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(pdf.fileName()).build());
        headers.setCacheControl("no-store");
        return new ResponseEntity<>(pdf.bytes(), headers, HttpStatus.OK);
    }

    // ---- settings

    @GetMapping("/route-settings")
    @PreAuthorize("@access.can('MOVEMENT_VIEW')")
    @Operation(summary = "Expected days in transit: the organisation's default and each route's")
    public ResponseEntity<ApiResponse<MovementSettings.RouteSettings>> routeSettings() {
        return ResponseEntity.ok(ApiResponse.success("Route settings retrieved successfully", HttpStatus.OK, settings.routes()));
    }

    @PutMapping("/route-settings")
    @PreAuthorize("@access.can('APPROVAL_RULE_MANAGE')")
    @Operation(summary = "Set the default expected days, or one route's (fromBranchId and toBranchId; days null removes it)")
    public ResponseEntity<ApiResponse<MovementSettings.RouteSettings>> setRoute(@RequestBody MovementSettings.RouteInput request) {
        return ResponseEntity.ok(ApiResponse.success("Route settings saved", HttpStatus.OK, settings.set(request)));
    }
}
