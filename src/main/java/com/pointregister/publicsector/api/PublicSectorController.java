package com.pointregister.publicsector.api;

import com.pointregister.exception.ApiError;
import com.pointregister.factory.Pagination;
import com.pointregister.publicsector.application.PublicSectorRules;
import com.pointregister.publicsector.application.PublicSectorService;
import com.pointregister.publicsector.domain.BoardSurvey;
import com.pointregister.records.PagedResult;
import com.pointregister.report.application.ReportWriter;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/**
 * The Public Sector pack: the PFM Act register (PFM_REGISTER), GV vehicles and embossing checks (GV_PLATES), the
 * Auditor-General's audit pack (AUDIT_PACK) and the board of survey (BOARD_OF_SURVEY). Each answers 404
 * FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@RestController
@NullMarked
@Tag(name = "Public sector")
public class PublicSectorController {
    private final PublicSectorService ps;

    public PublicSectorController(PublicSectorService ps) {
        this.ps = ps;
    }

    // ---- the PFM Act register

    @GetMapping("/public-sector/pfm-register")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The PFM Act register (?branchId=&sector=&pfmClass=&fundingSource=&page=&size=): each asset's PFM class, embossed number, "
            + "place, acquisition, funding, cost, depreciation, NBV, condition, custodian; totals by class and by funding source")
    public ResponseEntity<ApiResponse<PublicSectorService.PfmRegister>> pfmRegister(@RequestParam(required = false) @Nullable UUID branchId,
                                                                                   @RequestParam(required = false) @Nullable String sector,
                                                                                   @RequestParam(required = false) @Nullable String pfmClass,
                                                                                   @RequestParam(required = false) @Nullable String fundingSource,
                                                                                   @RequestParam(defaultValue = "0") int page,
                                                                                   @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(ApiResponse.success("PFM register retrieved successfully", HttpStatus.OK,
                ps.pfmRegister(branchId, sector, pfmClass, fundingSource, Pagination.pageRequest(page, size, 200))));
    }

    @GetMapping("/public-sector/pfm-register/export")
    @PreAuthorize("@access.can('REPORT_VIEW')")
    @Operation(summary = "The PFM Act register as a document (?format=pdf|xlsx&branchId=&sector=&disposition=inline): totals by class, then a table per class")
    public ResponseEntity<byte[]> pfmRegisterExport(@RequestParam(required = false) @Nullable String format, @RequestParam(required = false) @Nullable UUID branchId,
                                                    @RequestParam(required = false) @Nullable String sector,
                                                    @RequestParam(required = false) @Nullable String disposition) {
        return file(ps.pfmRegisterExport(branchId, sector, format(format)), disposition);
    }

    // ---- GV vehicles and embossing

    @GetMapping("/public-sector/vehicles")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "GV vehicles (?branchId=&sector=&flag=NO_PLATE|PLATE_INVALID|DUPLICATE_PLATE|DUPLICATE_CHASSIS|INSURANCE_EXPIRED|"
            + "ROADWORTHY_EXPIRED): plate, chassis, insurance and roadworthy expiry, flags, and how many have each flag")
    public ResponseEntity<ApiResponse<PublicSectorService.Vehicles>> vehicles(@RequestParam(required = false) @Nullable UUID branchId,
                                                                             @RequestParam(required = false) @Nullable String sector,
                                                                             @RequestParam(required = false) PublicSectorRules.@Nullable VehicleFlag flag) {
        return ResponseEntity.ok(ApiResponse.success("Vehicles retrieved successfully", HttpStatus.OK, ps.vehicles(branchId, sector, flag)));
    }

    @GetMapping("/public-sector/embossing")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Embossing (?branchId=&sector=&state=NOT_EMBOSSED|NEVER_CHECKED|MISMATCH|ILLEGIBLE|MISSING|DUE|OK&q=&page=&size=): each "
            + "asset's embossed number, its last check and its state (DUE: over 12 months); how many in each state")
    public ResponseEntity<ApiResponse<PublicSectorService.Embossing>> embossing(@RequestParam(required = false) @Nullable UUID branchId,
                                                                               @RequestParam(required = false) @Nullable String sector,
                                                                               @RequestParam(required = false) PublicSectorRules.@Nullable EmbossingState state,
                                                                               @RequestParam(required = false) @Nullable String q,
                                                                               @RequestParam(defaultValue = "0") int page,
                                                                               @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(ApiResponse.success("Embossing retrieved successfully", HttpStatus.OK,
                ps.embossing(branchId, sector, state, q, Pagination.pageRequest(page, size, 200))));
    }

    @PostMapping("/public-sector/embossing-checks")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "A round of embossing checks {checkedOn?, checkedBy?, checks: [{assetId, numberSeen?, result? ILLEGIBLE|MISSING, note?}]} "
            + "(at most 500), each saved on its own: MATCH or MISMATCH against the register, or as the checker says")
    public ResponseEntity<ApiResponse<PublicSectorService.ChecksSaved>> recordChecks(@RequestBody PublicSectorService.Checks request) {
        return ResponseEntity.ok(ApiResponse.success("Checks recorded", HttpStatus.OK, ps.recordChecks(request)));
    }

    @GetMapping("/public-sector/embossing-checks")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "An asset's embossing checks, latest first (?assetId=&page=&size=)")
    public ResponseEntity<ApiResponse<PagedResult<PublicSectorService.CheckView>>> checks(@RequestParam UUID assetId,
                                                                                         @RequestParam(defaultValue = "0") int page,
                                                                                         @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(ApiResponse.success("Checks retrieved successfully", HttpStatus.OK, ps.checks(assetId, Pagination.pageRequest(page, size, 200))));
    }

    // ---- the board of survey

    @GetMapping("/public-sector/board-surveys")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Boards of survey in reach (?status=OPEN|SUBMITTED|APPROVED|CANCELLED&branchId=), latest first")
    public ResponseEntity<ApiResponse<List<PublicSectorService.SurveyLine>>> surveys(@RequestParam(required = false) BoardSurvey.@Nullable Status status,
                                                                                    @RequestParam(required = false) @Nullable UUID branchId) {
        return ResponseEntity.ok(ApiResponse.success("Boards of survey retrieved successfully", HttpStatus.OK, ps.surveys(status, branchId)));
    }

    @GetMapping("/public-sector/board-surveys/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A board of survey and its assets with their findings")
    public ResponseEntity<ApiResponse<PublicSectorService.SurveyDetail>> survey(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Board of survey retrieved successfully", HttpStatus.OK, ps.survey(id)));
    }

    @PostMapping("/public-sector/board-surveys")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Convene a board {title, branchId, chair, members[], convenedOn?, assetIds[] or allAssets: true (the branch and below)}")
    public ResponseEntity<ApiResponse<PublicSectorService.SurveyDetail>> createSurvey(@RequestBody PublicSectorService.SurveyIn request) {
        return new ResponseEntity<>(ApiResponse.success("Board of survey convened", HttpStatus.CREATED, ps.createSurvey(request)), HttpStatus.CREATED);
    }

    @PostMapping("/public-sector/board-surveys/{id}/items")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Put more assets before an open board {assetIds}")
    public ResponseEntity<ApiResponse<PublicSectorService.SurveyDetail>> addAssets(@PathVariable UUID id, @RequestBody PublicSectorService.SurveyIn request) {
        return ResponseEntity.ok(ApiResponse.success("Assets added", HttpStatus.OK, ps.addAssets(id, request.assetIds())));
    }

    @PatchMapping("/public-sector/board-surveys/{id}/items/{itemId}")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "The board's finding on an asset {version, finding SERVICEABLE|REPAIRABLE|UNSERVICEABLE|OBSOLETE|MISSING, recommendation? "
            + "KEEP|REPAIR|DISPOSE_AUCTION|DISPOSE_SCRAP|TRANSFER|WRITE_OFF (default: what the finding calls for), conditionSeen?, note?}")
    public ResponseEntity<ApiResponse<PublicSectorService.ItemView>> recordFinding(@PathVariable UUID id, @PathVariable UUID itemId,
                                                                                  @RequestBody PublicSectorService.ItemIn request) {
        return ResponseEntity.ok(ApiResponse.success("Finding recorded", HttpStatus.OK, ps.recordFinding(id, itemId, request)));
    }

    @PostMapping("/public-sector/board-surveys/{id}/submit")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Submit the board's report {version, summary?}: every asset has its finding")
    public ResponseEntity<ApiResponse<PublicSectorService.SurveyDetail>> submit(@PathVariable UUID id, @RequestBody PublicSectorService.SurveyIn request) {
        return ResponseEntity.ok(ApiResponse.success("Report submitted", HttpStatus.OK, ps.submit(id, request)));
    }

    @PostMapping("/public-sector/board-surveys/{id}/approve")
    @PreAuthorize("@access.can('DISPOSAL_APPROVE')")
    @Operation(summary = "Approve the board's report {version} (not by the person who opened it): the disposals it recommends are raised as drafts")
    public ResponseEntity<ApiResponse<PublicSectorService.SurveyDetail>> approve(@PathVariable UUID id, @RequestBody PublicSectorService.SurveyIn request) {
        return ResponseEntity.ok(ApiResponse.success("Report approved", HttpStatus.OK, ps.approve(id, request)));
    }

    @GetMapping("/public-sector/board-surveys/{id}/report")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The board's report (?format=pdf|xlsx&disposition=inline) with lines for the chair and members")
    public ResponseEntity<byte[]> surveyReport(@PathVariable UUID id, @RequestParam(required = false) @Nullable String format,
                                               @RequestParam(required = false) @Nullable String disposition) {
        return file(ps.surveyReport(id, format(format)), disposition);
    }

    // ---- the audit pack

    @GetMapping("/public-sector/audit-pack")
    @PreAuthorize("@access.can('REPORT_VIEW')")
    @Operation(summary = "The Auditor-General's audit pack for a year (?year= (default last year)&format=pdf|xlsx&branchId=&sector=&disposition=inline): "
            + "the register by class, additions, disposals, moves, exceptions (missing, embossing, GV vehicles), boards of survey")
    public ResponseEntity<byte[]> auditPack(@RequestParam(required = false) @Nullable Integer year, @RequestParam(required = false) @Nullable String format,
                                            @RequestParam(required = false) @Nullable UUID branchId, @RequestParam(required = false) @Nullable String sector,
                                            @RequestParam(required = false) @Nullable String disposition) {
        return file(ps.auditPack(year, branchId, sector, format(format)), disposition);
    }

    private static ReportWriter.Format format(@Nullable String format) {
        ReportWriter.Format f = ReportWriter.Format.of(format);
        if (f == null) throw new ApiError(HttpStatus.BAD_REQUEST, "Choose pdf or xlsx.", "FORMAT_INVALID");
        return f;
    }

    private static ResponseEntity<byte[]> file(PublicSectorService.Document d, @Nullable String disposition) {
        ContentDisposition cd = ("inline".equalsIgnoreCase(disposition) ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(d.fileName(), StandardCharsets.UTF_8).build();
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, cd.toString()).contentType(MediaType.parseMediaType(d.contentType()))
                .body(d.bytes());
    }
}
