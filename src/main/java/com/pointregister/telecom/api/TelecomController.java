package com.pointregister.telecom.api;

import com.pointregister.factory.Pagination;
import com.pointregister.telecom.application.CpeService;
import com.pointregister.telecom.application.EndOfLifeService;
import com.pointregister.telecom.application.RackService;
import com.pointregister.telecom.application.TelecomRules;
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

/**
 * The Telecom and ICT Infrastructure pack: what is mounted where in each rack (RACK_POSITIONS), equipment at customers'
 * premises and its recovery (CUSTOMER_EQUIPMENT), and the plan for devices whose vendor support ends (END_OF_LIFE).
 * Each answers 404 FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@RestController
@NullMarked
@Tag(name = "Telecom")
public class TelecomController {
    /** Set when a list or summary stopped at its cap, as the other packs do. */
    static final String TRUNCATED = "X-Result-Truncated";
    private final RackService racks;
    private final CpeService cpe;
    private final EndOfLifeService eol;

    public TelecomController(RackService racks, CpeService cpe, EndOfLifeService eol) {
        this.racks = racks;
        this.cpe = cpe;
        this.eol = eol;
    }

    // ---- racks

    @GetMapping("/telecom/racks")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Racks in reach (?branchId=&sector=&q=): height, units used per face, how full, how many items")
    public ResponseEntity<ApiResponse<List<RackService.RackLine>>> racks(@RequestParam(required = false) @Nullable UUID branchId,
                                                                        @RequestParam(required = false) @Nullable String sector,
                                                                        @RequestParam(required = false) @Nullable String q) {
        return ResponseEntity.ok(ApiResponse.success("Racks retrieved successfully", HttpStatus.OK, racks.racks(branchId, sector, q)));
    }

    @GetMapping("/telecom/racks/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A rack's elevation: what is mounted at which units and faces, and the free runs of each face")
    public ResponseEntity<ApiResponse<RackService.Elevation>> rack(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Rack retrieved successfully", HttpStatus.OK, racks.rack(id)));
    }

    @GetMapping("/telecom/racks/{id}/candidates")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Assets that can be mounted in this rack (?q= code, name or serial): its branch, on the register, not a rack, "
            + "not mounted anywhere; with their Height in U; at most 50")
    public ResponseEntity<ApiResponse<List<RackService.Candidate>>> candidates(@PathVariable UUID id, @RequestParam(required = false) @Nullable String q) {
        return ResponseEntity.ok(ApiResponse.success("Assets retrieved successfully", HttpStatus.OK, racks.candidates(id, q)));
    }

    @PostMapping("/telecom/racks/{id}/mounts")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Mount an asset {assetId, unit (lowest U), units? (its Height in U, else 1), face? FRONT|REAR|FULL (FRONT), note?}")
    public ResponseEntity<ApiResponse<RackService.Elevation>> mount(@PathVariable UUID id, @RequestBody RackService.MountIn request) {
        return new ResponseEntity<>(ApiResponse.success("Mounted", HttpStatus.CREATED, racks.mount(id, request)), HttpStatus.CREATED);
    }

    @PostMapping("/telecom/mounts/{id}/move")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Move a mounted item {version, rackId? (another rack), unit?, face?}")
    public ResponseEntity<ApiResponse<RackService.Elevation>> move(@PathVariable UUID id, @RequestBody RackService.MoveIn request) {
        return ResponseEntity.ok(ApiResponse.success("Moved", HttpStatus.OK, racks.move(id, request)));
    }

    @PostMapping("/telecom/mounts/{id}/remove")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Take an item out of its rack {version, note?}")
    public ResponseEntity<ApiResponse<RackService.Elevation>> remove(@PathVariable UUID id, @RequestBody RackService.RemoveIn request) {
        return ResponseEntity.ok(ApiResponse.success("Removed", HttpStatus.OK, racks.remove(id, request)));
    }

    // ---- customer premises equipment

    @GetMapping("/telecom/cpe")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Customer equipment (?state=INSTALLED|ENDING|TO_RECOVER|OVERDUE|RECOVERED|LOST&q=&assetId=&branchId=&sector=&page=&size=), "
            + "with how many are in each state")
    public ResponseEntity<ApiResponse<CpeService.CpeList>> cpeList(@RequestParam(required = false) TelecomRules.@Nullable CpeState state,
                                                                  @RequestParam(required = false) @Nullable String q,
                                                                  @RequestParam(required = false) @Nullable UUID assetId,
                                                                  @RequestParam(required = false) @Nullable UUID branchId,
                                                                  @RequestParam(required = false) @Nullable String sector,
                                                                  @RequestParam(defaultValue = "0") int page,
                                                                  @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(ApiResponse.success("Customer equipment retrieved successfully", HttpStatus.OK,
                cpe.list(state, q, assetId, branchId, sector, Pagination.pageRequest(page, size, 200))));
    }

    @GetMapping("/telecom/cpe/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "An installation at a customer's premises")
    public ResponseEntity<ApiResponse<CpeService.CpeView>> cpe(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Customer equipment retrieved successfully", HttpStatus.OK, cpe.get(id)));
    }

    @PostMapping("/telecom/cpe")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Install equipment at a customer's premises {assetId, customerAccount, customerName, customerPhone?, address, lat?, lng?, "
            + "installedOn?, contractEnd?, technician?, note?}: the asset is with a third party until recovered")
    public ResponseEntity<ApiResponse<CpeService.CpeView>> install(@RequestBody CpeService.InstallIn request) {
        return new ResponseEntity<>(ApiResponse.success("Equipment installed", HttpStatus.CREATED, cpe.install(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/telecom/cpe/{id}")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Change the customer's details, address or contract end {version, ..., clearContractEnd?, clearPosition?}")
    public ResponseEntity<ApiResponse<CpeService.CpeView>> changeCpe(@PathVariable UUID id, @RequestBody CpeService.ChangeIn request) {
        return ResponseEntity.ok(ApiResponse.success("Customer equipment updated", HttpStatus.OK, cpe.change(id, request)));
    }

    @PostMapping("/telecom/cpe/{id}/recovery-request")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Ask for the equipment back {version, reason, dueDate?}")
    public ResponseEntity<ApiResponse<CpeService.CpeView>> requestRecovery(@PathVariable UUID id, @RequestBody CpeService.RecoveryIn request) {
        return ResponseEntity.ok(ApiResponse.success("Recovery requested", HttpStatus.OK, cpe.requestRecovery(id, request)));
    }

    @PostMapping("/telecom/cpe/{id}/recover")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Close an installation {version, outcome RECOVERED|LOST, on?, branchId?, locationId?, note?}: back in store, or missing")
    public ResponseEntity<ApiResponse<CpeService.CpeView>> recover(@PathVariable UUID id, @RequestBody CpeService.RecoverIn request) {
        return ResponseEntity.ok(ApiResponse.success("Installation closed", HttpStatus.OK, cpe.recover(id, request)));
    }

    // ---- end of life

    @GetMapping("/telecom/end-of-life")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Network equipment and servers by vendor support (?state=SUPPORTED|ENDING|ENDED|NO_DATE&plan=NONE|OPEN|DONE&"
            + "decision=REPLACE|EXTEND_SUPPORT|RETIRE|ACCEPT_RISK&q=&branchId=&sector=&page=&size=); ENDING: within 180 days")
    public ResponseEntity<ApiResponse<EndOfLifeService.DeviceList>> devices(@RequestParam(required = false) TelecomRules.@Nullable SupportState state,
                                                                           @RequestParam(required = false) EndOfLifeService.@Nullable PlanFilter plan,
                                                                           @RequestParam(required = false) TelecomRules.@Nullable Decision decision,
                                                                           @RequestParam(required = false) @Nullable String q,
                                                                           @RequestParam(required = false) @Nullable UUID branchId,
                                                                           @RequestParam(required = false) @Nullable String sector,
                                                                           @RequestParam(defaultValue = "0") int page,
                                                                           @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(ApiResponse.success("Devices retrieved successfully", HttpStatus.OK,
                eol.list(state, plan, decision, q, branchId, sector, Pagination.pageRequest(page, size, 200))));
    }

    @GetMapping("/telecom/end-of-life/summary")
    @PreAuthorize("@access.can('REPORT_VIEW')")
    @Operation(summary = "Support ending by year and by manufacturer and model (?branchId=&sector=), with the open plans' budget")
    public ResponseEntity<ApiResponse<EndOfLifeService.Summary>> eolSummary(@RequestParam(required = false) @Nullable UUID branchId,
                                                                           @RequestParam(required = false) @Nullable String sector) {
        EndOfLifeService.Summary summary = eol.summary(branchId, sector);
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        if (summary.truncated()) ok.header(TRUNCATED, "true");
        return ok.body(ApiResponse.success("Summary retrieved successfully", HttpStatus.OK, summary));
    }

    @GetMapping("/telecom/end-of-life/{assetId}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A device's vendor support and plan")
    public ResponseEntity<ApiResponse<EndOfLifeService.DeviceView>> device(@PathVariable UUID assetId) {
        return ResponseEntity.ok(ApiResponse.success("Device retrieved successfully", HttpStatus.OK, eol.get(assetId)));
    }

    @PutMapping("/telecom/end-of-life/{assetId}/plan")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Set a device's plan {version? (when it has one), decision, plannedOn?, budget?, extendedUntil? (EXTEND_SUPPORT), "
            + "replacementAssetId? (REPLACE; left out keeps the one chosen), clearReplacement?, note?}")
    public ResponseEntity<ApiResponse<EndOfLifeService.DeviceView>> plan(@PathVariable UUID assetId, @RequestBody EndOfLifeService.PlanIn request) {
        return ResponseEntity.ok(ApiResponse.success("Plan saved", HttpStatus.OK, eol.plan(assetId, request)));
    }

    @PostMapping("/telecom/end-of-life/{assetId}/plan/done")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Mark a device's plan carried out {version}")
    public ResponseEntity<ApiResponse<EndOfLifeService.DeviceView>> planDone(@PathVariable UUID assetId, @RequestBody EndOfLifeService.DoneIn request) {
        return ResponseEntity.ok(ApiResponse.success("Plan carried out", HttpStatus.OK, eol.done(assetId, request)));
    }
}
