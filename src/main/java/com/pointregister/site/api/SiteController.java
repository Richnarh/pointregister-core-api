package com.pointregister.site.api;

import com.pointregister.factory.Pagination;
import com.pointregister.records.PagedResult;
import com.pointregister.site.application.SiteService;
import com.pointregister.site.domain.CustomerSite;
import com.pointregister.site.domain.SitePlacement;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/** Assets at third-party sites: customer outlets and sites, placements, recovery and field audits. */
@RestController
@NullMarked
@Tag(name = "Customer sites")
public class SiteController {
    private static final int MAX_PAGE_SIZE = 100;

    private final SiteService sites;

    public SiteController(SiteService sites) {
        this.sites = sites;
    }

    @GetMapping("/sites")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Customer sites in reach, by name (?q=&status=&branchId=&sector=&page=&size=)")
    public ResponseEntity<ApiResponse<PagedResult<SiteService.SiteView>>> list(@RequestParam(required = false) @Nullable String q,
            @RequestParam(required = false) CustomerSite.@Nullable Status status, @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @Nullable String sector, @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(ApiResponse.success("Sites retrieved successfully", HttpStatus.OK,
                sites.sites(Pagination.pageRequest(page, size, MAX_PAGE_SIZE), q, status, branchId, sector)));
    }

    @GetMapping("/sites/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "One site with the assets placed there")
    public ResponseEntity<ApiResponse<SiteService.SiteView>> get(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Site retrieved successfully", HttpStatus.OK, sites.site(id)));
    }

    @PostMapping("/sites")
    @PreAuthorize("@access.can('SITE_MANAGE')")
    @Operation(summary = "A site {code, name, branchId, thirdPartyId?, sectorCode?, address?, contactName?, contactPhone?, lat?, lng?, featureId?, note?}")
    public ResponseEntity<ApiResponse<SiteService.SiteView>> create(@RequestBody SiteService.SiteIn request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Site created", HttpStatus.CREATED, sites.createSite(request)));
    }

    @PatchMapping("/sites/{id}")
    @PreAuthorize("@access.can('SITE_MANAGE')")
    @Operation(summary = "Change a site {version, ...; status CLOSED once nothing is placed there}")
    public ResponseEntity<ApiResponse<SiteService.SiteView>> update(@PathVariable UUID id, @RequestBody SiteService.SiteIn request) {
        return ResponseEntity.ok(ApiResponse.success("Site updated", HttpStatus.OK, sites.updateSite(id, request)));
    }

    @PostMapping("/sites/{id}/placements")
    @PreAuthorize("@access.can('SITE_MANAGE')")
    @Operation(summary = "Place assets at the site {assetIds, agreementRef?, deposit?}")
    public ResponseEntity<ApiResponse<List<SiteService.PlacementView>>> place(@PathVariable UUID id, @RequestBody SiteService.PlaceIn request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Assets placed", HttpStatus.CREATED, sites.place(id, request)));
    }

    @GetMapping("/sites/{id}/audits")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The site's audits, newest first")
    public ResponseEntity<ApiResponse<List<SiteService.AuditView>>> audits(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Audits retrieved successfully", HttpStatus.OK, sites.audits(id)));
    }

    @PostMapping("/sites/{id}/audits")
    @PreAuthorize("@access.can('SITE_AUDIT')")
    @Operation(summary = "Audit the site {lines: [{assetId, found?, note?}], lat?, lng?, note?, inspectionTemplateId?}; placed assets not listed count as not found")
    public ResponseEntity<ApiResponse<SiteService.AuditView>> audit(@PathVariable UUID id, @RequestBody SiteService.AuditIn request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Audit recorded", HttpStatus.CREATED, sites.audit(id, request)));
    }

    @GetMapping("/site-placements")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Placements in reach (?status=&siteId=&notAuditedDays=&branchId=&sector=&page=&size=)")
    public ResponseEntity<ApiResponse<PagedResult<SiteService.PlacementView>>> placements(
            @RequestParam(required = false) SitePlacement.@Nullable Status status, @RequestParam(required = false) @Nullable UUID siteId,
            @RequestParam(required = false) @Nullable Integer notAuditedDays, @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @Nullable String sector, @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(ApiResponse.success("Placements retrieved successfully", HttpStatus.OK,
                sites.placements(Pagination.pageRequest(page, size, MAX_PAGE_SIZE), status, siteId, notAuditedDays, branchId, sector)));
    }

    @PostMapping("/site-placements/{id}/recovery-request")
    @PreAuthorize("@access.can('SITE_MANAGE')")
    @Operation(summary = "Ask for the asset back {reason, dueDate?}")
    public ResponseEntity<ApiResponse<SiteService.PlacementView>> requestRecovery(@PathVariable UUID id,
                                                                                 @RequestBody SiteService.RecoveryRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Recovery requested", HttpStatus.OK, sites.requestRecovery(id, request)));
    }

    @PostMapping("/site-placements/{id}/recover")
    @PreAuthorize("@access.can('SITE_MANAGE')")
    @Operation(summary = "Close the placement {outcome RECOVERED (branchId?, locationId?) or LOST, note?, version? (the placement's: 409 VERSION_CONFLICT when stale)}")
    public ResponseEntity<ApiResponse<SiteService.PlacementView>> recover(@PathVariable UUID id, @RequestBody SiteService.Recover request) {
        return ResponseEntity.ok(ApiResponse.success("Placement closed", HttpStatus.OK, sites.recover(id, request)));
    }
}
