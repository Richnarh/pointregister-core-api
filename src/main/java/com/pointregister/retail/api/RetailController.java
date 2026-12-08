package com.pointregister.retail.api;

import com.pointregister.retail.application.RetailRules;
import com.pointregister.retail.application.RetailService;
import com.pointregister.retail.domain.RetailOutlet;
import com.pointregister.site.application.SiteService;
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
 * The Retail pack's own features on the customer sites block: outlets with their equipment and sales volumes
 * (OUTLET_ASSETS), the field audit plan and what the audits found (FIELD_AUDITS), and the assets to bring back
 * (RECOVERY). Placing, auditing and recovering an asset stay under {@code /sites} and {@code /site-placements}.
 * Each answers 404 FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@RestController
@NullMarked
@Tag(name = "Retail")
public class RetailController {
    private final RetailService retail;

    public RetailController(RetailService retail) {
        this.retail = retail;
    }

    @GetMapping("/retail/outlets")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Outlets (RETAIL customer sites) (?branchId=&route=&outletType=&flag=AUDIT_DUE|NOT_FOUND|BELOW_MINIMUM|RECOVERY_OPEN|NO_EQUIPMENT&q=): "
            + "their profile, equipment, last month's cases, next audit; counts by type and flag")
    public ResponseEntity<ApiResponse<RetailService.Outlets>> outlets(@RequestParam(required = false) @Nullable UUID branchId,
                                                                     @RequestParam(required = false) @Nullable String route,
                                                                     @RequestParam(required = false) RetailOutlet.@Nullable OutletType outletType,
                                                                     @RequestParam(required = false) RetailRules.@Nullable OutletFlag flag,
                                                                     @RequestParam(required = false) @Nullable String q) {
        RetailService.Outlets outlets = retail.outlets(branchId, route, outletType, flag, q);
        return listed(outlets.truncated()).body(ApiResponse.success("Outlets retrieved successfully", HttpStatus.OK, outlets));
    }

    @GetMapping("/retail/outlets/{siteId}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "An outlet with its equipment (six months of cases each), its last audits and its cases of 12 months")
    public ResponseEntity<ApiResponse<RetailService.OutletDetail>> outlet(@PathVariable UUID siteId) {
        return ResponseEntity.ok(ApiResponse.success("Outlet retrieved successfully", HttpStatus.OK, retail.outlet(siteId)));
    }

    @PatchMapping("/retail/outlets/{siteId}")
    @PreAuthorize("@access.can('SITE_MANAGE')")
    @Operation(summary = "An outlet's profile {version? (once it has one), outletType? SHOP|SUPERMARKET|KIOSK|BAR|RESTAURANT|HOTEL|WHOLESALER|"
            + "FUEL_STATION|OTHER, route?, salesRep?, auditDays? (7-365, default 90), note?}; \"\" empties a text")
    public ResponseEntity<ApiResponse<RetailService.OutletView>> updateOutlet(@PathVariable UUID siteId,
                                                                             @RequestBody RetailService.OutletChange request) {
        return ResponseEntity.ok(ApiResponse.success("Outlet saved", HttpStatus.OK, retail.updateOutlet(siteId, request)));
    }

    @GetMapping("/retail/volumes")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Cases sold through placed assets (?siteId=&placementId=&branchId=&from=&to= months, default the last 12), newest first, "
            + "with the cases by month")
    public ResponseEntity<ApiResponse<RetailService.Volumes>> volumes(
            @RequestParam(required = false) @Nullable UUID siteId, @RequestParam(required = false) @Nullable UUID placementId,
            @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to) {
        RetailService.Volumes volumes = retail.volumes(siteId, placementId, branchId, from, to);
        return listed(volumes.truncated()).body(ApiResponse.success("Volumes retrieved successfully", HttpStatus.OK, volumes));
    }

    @PostMapping("/retail/volumes")
    @PreAuthorize("@access.can('SITE_MANAGE') or @access.can('SITE_AUDIT')")
    @Operation(summary = "A month's cases {month (any day of it), lines: [{placementId, cases, note? (left out: kept), clearNote?, version? (replacing a figure)}]}; a second figure for a month replaces the first")
    public ResponseEntity<ApiResponse<List<RetailService.VolumeView>>> recordVolumes(@RequestBody RetailService.VolumeIn request) {
        return new ResponseEntity<>(ApiResponse.success("Volumes recorded", HttpStatus.CREATED, retail.recordVolumes(request)), HttpStatus.CREATED);
    }

    @DeleteMapping("/retail/volumes/{id}")
    @PreAuthorize("@access.can('SITE_MANAGE') or @access.can('SITE_AUDIT')")
    @Operation(summary = "Take away a month's figure entered by mistake (?version=); the month then has no figure")
    public ResponseEntity<ApiResponse<Void>> deleteVolume(@PathVariable UUID id, @RequestParam(required = false) @Nullable Long version) {
        retail.deleteVolume(id, version);
        return ResponseEntity.ok(ApiResponse.success("Figure removed", HttpStatus.OK, null));
    }

    @GetMapping("/retail/routes")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The routes of the outlets in reach (?branchId=) with their outlets and equipment, by name, then route null (outlets with none: ?route=none)")
    public ResponseEntity<ApiResponse<RetailService.Routes>> routes(@RequestParam(required = false) @Nullable UUID branchId) {
        RetailService.Routes routes = retail.routes(branchId);
        return listed(routes.truncated()).body(ApiResponse.success("Routes retrieved successfully", HttpStatus.OK, routes));
    }

    @GetMapping("/retail/audit-plan")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Outlets due a field audit within ?days= (default 14), by route, soonest first (?branchId=&route=)")
    public ResponseEntity<ApiResponse<RetailService.AuditPlan>> auditPlan(@RequestParam(required = false) @Nullable UUID branchId,
                                                                         @RequestParam(required = false) @Nullable String route,
                                                                         @RequestParam(required = false) @Nullable Integer days) {
        return ResponseEntity.ok(ApiResponse.success("Audit plan retrieved successfully", HttpStatus.OK, retail.auditPlan(branchId, route, days)));
    }

    @GetMapping("/retail/audits/summary")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "What the field audits found (?branchId=&from=&to=, default the last six months): found and missing, by month and route")
    public ResponseEntity<ApiResponse<RetailService.AuditSummary>> auditSummary(
            @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to) {
        return ResponseEntity.ok(ApiResponse.success("Audit summary retrieved successfully", HttpStatus.OK, retail.auditSummary(branchId, from, to)));
    }

    @GetMapping("/retail/recovery")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Assets to bring back (?branchId=&reason=NOT_FOUND|BELOW_MINIMUM|NO_SALES), recoveries asked for (overdue first), "
            + "and the last 12 months' recovered and lost")
    public ResponseEntity<ApiResponse<RetailService.Recovery>> recovery(@RequestParam(required = false) @Nullable UUID branchId,
                                                                       @RequestParam(required = false) RetailRules.@Nullable RecoveryReason reason) {
        RetailService.Recovery recovery = retail.recovery(branchId, reason);
        return listed(recovery.truncated()).body(ApiResponse.success("Recovery retrieved successfully", HttpStatus.OK, recovery));
    }

    @PostMapping("/retail/recovery/requests")
    @PreAuthorize("@access.can('SITE_MANAGE')")
    @Operation(summary = "Ask for placed assets back {placements: [{placementId, version}] (at most 200), reason, dueDate?}; each is then recovered under /site-placements/{id}/recover")
    public ResponseEntity<ApiResponse<List<SiteService.PlacementView>>> requestRecovery(@RequestBody RetailService.RecoveryIn request) {
        return new ResponseEntity<>(ApiResponse.success("Recovery requested", HttpStatus.CREATED, retail.requestRecovery(request)), HttpStatus.CREATED);
    }

    /** {@code X-Result-Truncated: true} when a list stopped at its 5,000 rows. */
    private static ResponseEntity.BodyBuilder listed(boolean truncated) {
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        if (truncated) ok.header("X-Result-Truncated", "true");
        return ok;
    }
}
