package com.pointregister.asset.api;

import com.pointregister.asset.application.AssetService;
import com.pointregister.asset.domain.Asset;
import com.pointregister.factory.Pagination;
import com.pointregister.factory.SyncCursor;
import com.pointregister.media.application.MediaService;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** The asset register, limited to the assets of branches the membership can reach. */
@RestController
@NullMarked
@Tag(name = "Assets")
@RequestMapping("/assets")
public class AssetController {
    private static final int MAX_PAGE_SIZE = 100;
    /** Sortable columns (entity properties); anything else is refused rather than passed to the query. */
    static final Set<String> SORTABLE = Set.of("name", "code", "status", "createdAt", "updatedAt", "acquisitionDate", "acquisitionCost");

    private final AssetService assets;

    public AssetController(AssetService assets) {
        this.assets = assets;
    }

    @GetMapping
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A page of assets (?page=0&size=25&sort=name,asc&sector=&categoryId=&branchId=&branchOnly=&custodianMembershipId=&noCustodian="
            + "&status=&q=): branchId is that branch and those below it, or only that branch with branchOnly=true; custodianMembershipId: in that "
            + "member's custody; noCustodian=true: in no one's custody. " + SyncCursor.DOC)
    public ResponseEntity<ApiResponse<PagedResult<AssetService.AssetView>>> list(
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "25") int size,
            @RequestParam(required = false) @Nullable String sort, @RequestParam(required = false) @Nullable String sector,
            @RequestParam(required = false) @Nullable UUID categoryId, @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) Asset.@Nullable Status status, @RequestParam(required = false) @Nullable String q,
            @RequestParam(required = false) @Nullable Boolean branchOnly, @RequestParam(required = false) @Nullable UUID custodianMembershipId,
            @RequestParam(required = false) @Nullable Boolean noCustodian,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) @Nullable OffsetDateTime updatedSince,
            @RequestParam(required = false) @Nullable String cursor) {
        SyncCursor.Window window = SyncCursor.Window.of(updatedSince, cursor);
        return ResponseEntity.ok(ApiResponse.success("Assets retrieved successfully", HttpStatus.OK,
                assets.list(window != null ? Pagination.pageRequest(0, size, MAX_PAGE_SIZE) : pageable(page, size, sort), sector,
                        categoryId, branchId, status, q,
                        new AssetService.ListFilter(Boolean.TRUE.equals(branchOnly), custodianMembershipId, Boolean.TRUE.equals(noCustodian)),
                        window)));
    }

    @GetMapping("/summary")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The All sectors view: assets per reachable sector and status, with their cost per currency "
            + "(?branchId=: that branch and those below it; ?sector=: that sector only)")
    public ResponseEntity<ApiResponse<AssetService.Summary>> summary(@RequestParam(required = false) @Nullable UUID branchId,
                                                                    @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Summary retrieved successfully", HttpStatus.OK, assets.summary(branchId, sector)));
    }

    @PostMapping
    @PreAuthorize("@access.can('ASSET_CREATE')")
    @Operation(summary = "Register an asset; branchId may be left out when you reach only one open branch")
    public ResponseEntity<ApiResponse<AssetService.AssetView>> create(@RequestBody AssetService.NewAsset request) {
        return new ResponseEntity<>(ApiResponse.success("Asset registered", HttpStatus.CREATED, assets.create(request)), HttpStatus.CREATED);
    }

    @GetMapping("/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Fetch an asset")
    public ResponseEntity<ApiResponse<AssetService.AssetView>> get(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Asset retrieved successfully", HttpStatus.OK, assets.get(id)));
    }

    @PatchMapping("/{id}")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Edit an asset (send the version read; clear lists values to empty; attributes replaces the object)")
    public ResponseEntity<ApiResponse<AssetService.AssetView>> update(@PathVariable UUID id, @RequestBody AssetService.AssetChange request) {
        return ResponseEntity.ok(ApiResponse.success("Asset updated", HttpStatus.OK, assets.update(id, request)));
    }

    @GetMapping("/{id}/events")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The asset's history, oldest first")
    public ResponseEntity<ApiResponse<List<AssetService.EventView>>> events(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Events retrieved successfully", HttpStatus.OK, assets.events(id)));
    }

    /** An uploaded, confirmed file to attach; {@code lock} makes it evidence (never changed or removed again). */
    public record AttachMediaRequest(@Nullable UUID mediaId, @Nullable Boolean lock) {
        boolean locked() {
            return Boolean.TRUE.equals(lock);
        }
    }

    @GetMapping("/{id}/media")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The photos, videos and documents on the asset, oldest first")
    public ResponseEntity<ApiResponse<List<MediaService.MediaView>>> media(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Media retrieved successfully", HttpStatus.OK, assets.media(id)));
    }

    @PostMapping("/{id}/media")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Attach an uploaded file to the asset (lock: true makes it evidence)")
    public ResponseEntity<ApiResponse<MediaService.MediaView>> attach(@PathVariable UUID id, @RequestBody AttachMediaRequest request) {
        return ResponseEntity.ok(ApiResponse.success("File attached", HttpStatus.OK,
                assets.attachMedia(id, null, request.mediaId(), request.locked())));
    }

    @GetMapping("/{id}/events/{eventId}/media")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The files on one of the asset's events (evidence)")
    public ResponseEntity<ApiResponse<List<MediaService.MediaView>>> eventMedia(@PathVariable UUID id, @PathVariable UUID eventId) {
        return ResponseEntity.ok(ApiResponse.success("Media retrieved successfully", HttpStatus.OK, assets.eventMedia(id, eventId)));
    }

    @PostMapping("/{id}/events/{eventId}/media")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Attach an uploaded file to one of the asset's events as evidence (lock defaults to true)")
    public ResponseEntity<ApiResponse<MediaService.MediaView>> attachToEvent(@PathVariable UUID id, @PathVariable UUID eventId,
                                                                            @RequestBody AttachMediaRequest request) {
        boolean lock = request.lock() == null || request.lock();
        return ResponseEntity.ok(ApiResponse.success("File attached", HttpStatus.OK,
                assets.attachMedia(id, eventId, request.mediaId(), lock)));
    }

    static Pageable pageable(int page, int size, @Nullable String sort) {
        Pageable pageable = Pagination.pageRequest(page, size, MAX_PAGE_SIZE);
        if (sort == null || sort.isBlank()) return pageable;
        String[] parts = sort.split(",");
        String field = parts[0].trim();
        if (!SORTABLE.contains(field)) {
            throw new com.pointregister.exception.ApiError(HttpStatus.BAD_REQUEST, "Cannot sort by " + field + ".", "SORT_INVALID");
        }
        Sort.Direction direction = parts.length > 1 && parts[1].trim().equalsIgnoreCase("desc") ? Sort.Direction.DESC : Sort.Direction.ASC;
        return PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(), Sort.by(direction, field));
    }
}
