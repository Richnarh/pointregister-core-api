package com.pointregister.stocktake.api;

import com.pointregister.factory.Pagination;
import com.pointregister.factory.SyncCursor;
import com.pointregister.records.PagedResult;
import com.pointregister.stocktake.application.StocktakeService;
import com.pointregister.stocktake.domain.Stocktake;
import com.pointregister.stocktake.domain.StocktakeLine;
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

/** Stock-takes: draft, start, scan or tick, finish counting, reconcile, close. */
@RestController
@RequestMapping("/stocktakes")
@NullMarked
@Tag(name = "Stock-take")
public class StocktakeController {
    private static final int MAX_PAGE_SIZE = 200;
    private static final String READ = "@access.can('STOCKTAKE_MANAGE') or @access.can('STOCKTAKE_COUNT') or @access.can('INVENTORY_VIEW')";

    private final StocktakeService stocktakes;

    public StocktakeController(StocktakeService stocktakes) {
        this.stocktakes = stocktakes;
    }

    @GetMapping
    @PreAuthorize(READ)
    @Operation(summary = "Stock-takes, newest first (?status=&branchId= (and below)&sector=&page=&size=). " + SyncCursor.DOC)
    public ResponseEntity<ApiResponse<PagedResult<StocktakeService.StocktakeView>>> list(
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "25") int size,
            @RequestParam(required = false) Stocktake.@Nullable Status status, @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @Nullable String sector,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) @Nullable OffsetDateTime updatedSince,
            @RequestParam(required = false) @Nullable String cursor) {
        SyncCursor.Window window = SyncCursor.Window.of(updatedSince, cursor);
        return ResponseEntity.ok(ApiResponse.success("Stock-takes retrieved successfully", HttpStatus.OK,
                stocktakes.list(Pagination.pageRequest(window != null ? 0 : page, size, MAX_PAGE_SIZE), status, branchId, sector, window)));
    }

    @PostMapping
    @PreAuthorize("@access.can('STOCKTAKE_MANAGE')")
    @Operation(summary = "Draft a stock-take of a branch (locationIds: the locations counted, each with the rooms below; none: all)")
    public ResponseEntity<ApiResponse<StocktakeService.StocktakeView>> create(@RequestBody StocktakeService.NewStocktake request) {
        return new ResponseEntity<>(ApiResponse.success("Stock-take created", HttpStatus.CREATED, stocktakes.create(request)),
                HttpStatus.CREATED);
    }

    @GetMapping("/{id}")
    @PreAuthorize(READ)
    @Operation(summary = "One stock-take with its counts by result (?sector=: of that sector's assets only)")
    public ResponseEntity<ApiResponse<StocktakeService.StocktakeView>> get(@PathVariable UUID id,
                                                                          @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Stock-take retrieved successfully", HttpStatus.OK, stocktakes.get(id, sector)));
    }

    @PatchMapping("/{id}")
    @PreAuthorize("@access.can('STOCKTAKE_MANAGE')")
    @Operation(summary = "Change a draft's name, note or locations (send the version read)")
    public ResponseEntity<ApiResponse<StocktakeService.StocktakeView>> update(@PathVariable UUID id,
                                                                             @RequestBody StocktakeService.StocktakeChange request) {
        return ResponseEntity.ok(ApiResponse.success("Stock-take updated", HttpStatus.OK, stocktakes.update(id, request)));
    }

    @PostMapping("/{id}/start")
    @PreAuthorize("@access.can('STOCKTAKE_MANAGE')")
    @Operation(summary = "Start counting: the assets expected are listed and held until the stock-take closes")
    public ResponseEntity<ApiResponse<StocktakeService.StocktakeView>> start(@PathVariable UUID id, @RequestBody StocktakeService.Step request) {
        return ResponseEntity.ok(ApiResponse.success("Stock-take started", HttpStatus.OK, stocktakes.start(id, request)));
    }

    @PostMapping("/{id}/scans")
    @PreAuthorize("@access.can('STOCKTAKE_COUNT') or @access.can('STOCKTAKE_MANAGE')")
    @Operation(summary = "A batch of scans (code) or ticks (assetId), each with a clientId and optionally the locationId where found")
    public ResponseEntity<ApiResponse<StocktakeService.ScanResult>> scans(@PathVariable UUID id,
                                                                         @RequestBody StocktakeService.ScanBatch request) {
        return ResponseEntity.ok(ApiResponse.success("Scans recorded", HttpStatus.OK, stocktakes.scan(id, request)));
    }

    @PostMapping("/{id}/finish-count")
    @PreAuthorize("@access.can('STOCKTAKE_MANAGE')")
    @Operation(summary = "End counting: what was not found is missing, and reconciling starts")
    public ResponseEntity<ApiResponse<StocktakeService.StocktakeView>> finishCount(@PathVariable UUID id,
                                                                                  @RequestBody StocktakeService.Step request) {
        return ResponseEntity.ok(ApiResponse.success("Counting finished", HttpStatus.OK, stocktakes.finishCount(id, request)));
    }

    @GetMapping("/{id}/lines")
    @PreAuthorize(READ)
    @Operation(summary = "The lines (?result=FOUND|WRONG_LOCATION|UNEXPECTED|MISSING|PENDING&toReconcile=true&sector=&page=&size=)")
    public ResponseEntity<ApiResponse<PagedResult<StocktakeService.LineView>>> lines(
            @PathVariable UUID id, @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "50") int size,
            @RequestParam(required = false) StocktakeLine.@Nullable Result result, @RequestParam(defaultValue = "false") boolean toReconcile,
            @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Lines retrieved successfully", HttpStatus.OK,
                stocktakes.lines(id, Pagination.pageRequest(page, size, MAX_PAGE_SIZE), result, toReconcile, sector)));
    }

    @PostMapping("/{id}/reconcile")
    @PreAuthorize("@access.can('STOCKTAKE_MANAGE')")
    @Operation(summary = "Reconcile lines: MARK_MISSING, RELOCATE, MARK_FOUND or IGNORE (with a note)")
    public ResponseEntity<ApiResponse<List<StocktakeService.LineView>>> reconcile(@PathVariable UUID id,
                                                                                 @RequestBody StocktakeService.Resolutions request) {
        return ResponseEntity.ok(ApiResponse.success("Lines reconciled", HttpStatus.OK, stocktakes.reconcile(id, request)));
    }

    @PostMapping("/{id}/unknown-codes")
    @PreAuthorize("@access.can('STOCKTAKE_MANAGE')")
    @Operation(summary = "Settle a code scanned that matched no asset: taken on charge (assetId: the asset registered for it since) or left off the register (note)")
    public ResponseEntity<ApiResponse<StocktakeService.ExtraView>> settleUnknown(@PathVariable UUID id, @RequestBody StocktakeService.ExtraIn request) {
        return ResponseEntity.ok(ApiResponse.success("Code settled", HttpStatus.OK, stocktakes.settleUnknown(id, request)));
    }

    @PostMapping("/{id}/close")
    @PreAuthorize("@access.can('STOCKTAKE_MANAGE')")
    @Operation(summary = "Close a reconciled stock-take (409 SEPARATE_CLOSER_REQUIRED: someone other than who wrote off or ignored differences closes it)")
    public ResponseEntity<ApiResponse<StocktakeService.StocktakeView>> close(@PathVariable UUID id, @RequestBody StocktakeService.Step request) {
        return ResponseEntity.ok(ApiResponse.success("Stock-take closed", HttpStatus.OK, stocktakes.close(id, request)));
    }

    @PostMapping("/{id}/cancel")
    @PreAuthorize("@access.can('STOCKTAKE_MANAGE')")
    @Operation(summary = "Cancel a draft or an open stock-take (adjustments already made stay)")
    public ResponseEntity<ApiResponse<StocktakeService.StocktakeView>> cancel(@PathVariable UUID id, @RequestBody StocktakeService.Step request) {
        return ResponseEntity.ok(ApiResponse.success("Stock-take cancelled", HttpStatus.OK, stocktakes.cancel(id, request)));
    }

    @GetMapping("/{id}/variance")
    @PreAuthorize(READ)
    @Operation(summary = "The variance report: counts and cost by result, unknown codes, how differences were settled "
            + "(?sector=: of that sector's assets only)")
    public ResponseEntity<ApiResponse<StocktakeService.Variance>> variance(@PathVariable UUID id,
                                                                          @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Variance retrieved successfully", HttpStatus.OK, stocktakes.variance(id, sector)));
    }
}
