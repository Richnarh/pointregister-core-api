package com.pointregister.ngo.api;

import com.pointregister.factory.Pagination;
import com.pointregister.ngo.application.*;
import com.pointregister.ngo.domain.DonorApproval;
import com.pointregister.ngo.domain.ProjectHandover;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The NGOs and Development pack: donors and their grants with the assets each paid for (DONOR_GRANTS), donor reports
 * (DONOR_REPORTS), the donor's approval before grant-funded assets leave (DONOR_APPROVED_DISPOSAL) and the
 * end-of-project handover (PROJECT_HANDOVER). Each answers 404 FEATURE_NOT_ENABLED to an organisation whose sectors do
 * not include it.
 */
@RestController
@NullMarked
@Tag(name = "NGO")
public class NgoController {
    /** Set when a list stopped at its cap, as the other packs do. */
    static final String TRUNCATED = "X-Result-Truncated";
    private final GrantService grants;
    private final DonorApprovalService approvals;
    private final HandoverService handovers;
    private final DonorReportService reports;

    public NgoController(GrantService grants, DonorApprovalService approvals, HandoverService handovers, DonorReportService reports) {
        this.grants = grants;
        this.approvals = approvals;
        this.handovers = handovers;
        this.reports = reports;
    }

    // ---- donors

    @GetMapping("/ngo/donors")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Donors by name (?q= name, country or contact), with how many grants each has")
    public ResponseEntity<ApiResponse<List<GrantService.DonorView>>> donors(@RequestParam(required = false) @Nullable String q) {
        return ResponseEntity.ok(ApiResponse.success("Donors retrieved successfully", HttpStatus.OK, grants.donors(q)));
    }

    @GetMapping("/ngo/donors/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A donor")
    public ResponseEntity<ApiResponse<GrantService.DonorView>> donor(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Donor retrieved successfully", HttpStatus.OK, grants.donor(id)));
    }

    @PostMapping("/ngo/donors")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Add a donor {name, country?, contactName?, contactEmail?, contactPhone?, note?}")
    public ResponseEntity<ApiResponse<GrantService.DonorView>> createDonor(@RequestBody GrantService.DonorIn request) {
        return new ResponseEntity<>(ApiResponse.success("Donor added", HttpStatus.CREATED, grants.createDonor(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/ngo/donors/{id}")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Change a donor {version, name?, country?, contactName?, contactEmail?, contactPhone?, note?, "
            + "clear? [country, contactName, contactEmail, contactPhone, note]}; a new name is written on the assets its grants paid for")
    public ResponseEntity<ApiResponse<GrantService.DonorView>> changeDonor(@PathVariable UUID id, @RequestBody GrantService.DonorChangeIn request) {
        return ResponseEntity.ok(ApiResponse.success("Donor updated", HttpStatus.OK, grants.changeDonor(id, request)));
    }

    @GetMapping("/ngo/donors/{id}/report")
    @PreAuthorize("@access.can('REPORT_VIEW')")
    @Operation(summary = "A donor's report: each grant's budget, spend, assets bought, assets that left and approvals pending (?from=&to=&branchId=&sector=; "
            + "with the switchers, only grants that paid for assets in that scope)")
    public ResponseEntity<ApiResponse<DonorReportService.DonorReport>> donorReport(@PathVariable UUID id,
                                                                                  @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
                                                                                  @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to,
                                                                                  @RequestParam(required = false) @Nullable UUID branchId,
                                                                                  @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Report retrieved successfully", HttpStatus.OK, reports.donor(id, from, to, branchId, sector)));
    }

    // ---- grants

    @GetMapping("/ngo/grants")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Grants (?donorId=&state=ACTIVE|ENDING|ENDED|CLOSED&q=&branchId=&sector=&page=&size=), active ones first by end date, with how many are "
            + "in each state; ENDING: ends within 90 days; with the switchers, the grants that paid for assets there, their counts and totals there")
    public ResponseEntity<ApiResponse<GrantService.GrantList>> grants(@RequestParam(required = false) @Nullable UUID donorId,
                                                                     @RequestParam(required = false) NgoRules.@Nullable GrantState state,
                                                                     @RequestParam(required = false) @Nullable String q,
                                                                     @RequestParam(required = false) @Nullable UUID branchId,
                                                                     @RequestParam(required = false) @Nullable String sector,
                                                                     @RequestParam(defaultValue = "0") int page,
                                                                     @RequestParam(defaultValue = "25") int size) {
        GrantService.GrantList list = grants.grants(donorId, state, q, branchId, sector, Pagination.pageRequest(page, size, 200));
        return truncated(list.truncated()).body(ApiResponse.success("Grants retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/ngo/grants/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A grant with what it paid for in reach")
    public ResponseEntity<ApiResponse<GrantService.GrantView>> grant(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Grant retrieved successfully", HttpStatus.OK, grants.grant(id)));
    }

    @PostMapping("/ngo/grants")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Record a grant {donorId, number, projectName, currency, budget?, startsOn, endsOn?, "
            + "titleHolder? ORGANISATION|DONOR|BENEFICIARY|GOVERNMENT, needsApproval? (true), note?}")
    public ResponseEntity<ApiResponse<GrantService.GrantView>> createGrant(@RequestBody GrantService.GrantIn request) {
        return new ResponseEntity<>(ApiResponse.success("Grant recorded", HttpStatus.CREATED, grants.createGrant(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/ngo/grants/{id}")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Change a grant {version, donorId?, number?, projectName?, currency?, budget?, startsOn?, endsOn?, titleHolder?, "
            + "needsApproval? (for assets linked from now on), note?, clear? [budget, endsOn, note]}; written on the assets it paid for")
    public ResponseEntity<ApiResponse<GrantService.GrantView>> changeGrant(@PathVariable UUID id, @RequestBody GrantService.GrantChangeIn request) {
        return ResponseEntity.ok(ApiResponse.success("Grant updated", HttpStatus.OK, grants.changeGrant(id, request)));
    }

    @PostMapping("/ngo/grants/{id}/close")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Close a grant {version}: no more assets join it")
    public ResponseEntity<ApiResponse<GrantService.GrantView>> closeGrant(@PathVariable UUID id, @RequestBody GrantService.VersionIn request) {
        return ResponseEntity.ok(ApiResponse.success("Grant closed", HttpStatus.OK, grants.close(id, request)));
    }

    @PostMapping("/ngo/grants/{id}/reopen")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Reopen a closed grant {version}")
    public ResponseEntity<ApiResponse<GrantService.GrantView>> reopenGrant(@PathVariable UUID id, @RequestBody GrantService.VersionIn request) {
        return ResponseEntity.ok(ApiResponse.success("Grant reopened", HttpStatus.OK, grants.reopen(id, request)));
    }

    @GetMapping("/ngo/grants/{id}/assets")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The assets a grant paid for, in reach (?q=&branchId=&sector=&page=&size=), with the donor's share and the amount funded")
    public ResponseEntity<ApiResponse<PagedResult<GrantService.FundedAsset>>> grantAssets(@PathVariable UUID id,
                                                                                         @RequestParam(required = false) @Nullable String q,
                                                                                         @RequestParam(required = false) @Nullable UUID branchId,
                                                                                         @RequestParam(required = false) @Nullable String sector,
                                                                                         @RequestParam(defaultValue = "0") int page,
                                                                                         @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(ApiResponse.success("Assets retrieved successfully", HttpStatus.OK,
                grants.grantAssets(id, q, branchId, sector, Pagination.pageRequest(page, size, 200))));
    }

    @PostMapping("/ngo/grants/{id}/assets")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "The grant paid for these assets {assetIds, sharePercent? (100), fundedAmount? (one asset), needsApproval? (the grant's), note?}")
    public ResponseEntity<ApiResponse<List<GrantService.FundedAsset>>> link(@PathVariable UUID id, @RequestBody GrantService.LinkIn request) {
        return ResponseEntity.ok(ApiResponse.success("Assets linked", HttpStatus.OK, grants.link(id, request)));
    }

    @GetMapping("/ngo/grants/{id}/report")
    @PreAuthorize("@access.can('REPORT_VIEW')")
    @Operation(summary = "A grant's donor report (?from=&to=, the grant's start to today by default; ?branchId=&sector= narrow it to those assets): its assets, spend against the budget, "
            + "assets bought and left in the period, the donor's approvals")
    public ResponseEntity<ApiResponse<DonorReportService.GrantReport>> grantReport(@PathVariable UUID id,
                                                                                  @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
                                                                                  @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to,
                                                                                  @RequestParam(required = false) @Nullable UUID branchId,
                                                                                  @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Report retrieved successfully", HttpStatus.OK, reports.grant(id, from, to, branchId, sector)));
    }

    @PatchMapping("/ngo/grant-assets/{id}")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Change what a grant paid for an asset {version, sharePercent?, fundedAmount?, needsApproval?, note?, clear? [fundedAmount, note]}")
    public ResponseEntity<ApiResponse<GrantService.FundedAsset>> changeLink(@PathVariable UUID id, @RequestBody GrantService.LinkChangeIn request) {
        return ResponseEntity.ok(ApiResponse.success("Funding updated", HttpStatus.OK, grants.changeLink(id, request)));
    }

    @PostMapping("/ngo/grant-assets/{id}/unlink")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Take an asset off its grant {version}")
    public ResponseEntity<ApiResponse<Void>> unlink(@PathVariable UUID id, @RequestBody GrantService.VersionIn request) {
        grants.unlink(id, request);
        return ResponseEntity.ok(ApiResponse.success("Asset taken off the grant", HttpStatus.OK, null));
    }

    @GetMapping("/ngo/assets/{assetId}/funding")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The grant that paid for an asset, or null")
    public ResponseEntity<ApiResponse<GrantService.@Nullable FundedAsset>> funding(@PathVariable UUID assetId) {
        return ResponseEntity.ok(ApiResponse.success("Funding retrieved successfully", HttpStatus.OK, grants.funding(assetId)));
    }

    // ---- donor approvals

    @GetMapping("/ngo/donor-approvals")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The donor's approvals (?grantId=&status=REQUESTED|APPROVED|REFUSED|WITHDRAWN&assetId=&q=&branchId=&sector=&page=&size=), newest first; "
            + "with the switchers, those covering assets there")
    public ResponseEntity<ApiResponse<DonorApprovalService.ApprovalList>> approvals(@RequestParam(required = false) @Nullable UUID grantId,
                                                                                  @RequestParam(required = false) DonorApproval.@Nullable Status status,
                                                                                  @RequestParam(required = false) @Nullable UUID assetId,
                                                                                  @RequestParam(required = false) @Nullable String q,
                                                                                  @RequestParam(required = false) @Nullable UUID branchId,
                                                                                  @RequestParam(required = false) @Nullable String sector,
                                                                                  @RequestParam(defaultValue = "0") int page,
                                                                                  @RequestParam(defaultValue = "25") int size) {
        DonorApprovalService.ApprovalList list = approvals.list(grantId, status, assetId, q, branchId, sector, Pagination.pageRequest(page, size, 200));
        return truncated(list.truncated()).body(ApiResponse.success("Approvals retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/ngo/donor-approvals/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A request for the donor's approval and its answer")
    public ResponseEntity<ApiResponse<DonorApprovalService.ApprovalView>> approval(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Approval retrieved successfully", HttpStatus.OK, approvals.get(id)));
    }

    @PostMapping("/ngo/donor-approvals")
    @PreAuthorize("@access.can('DISPOSAL_REQUEST')")
    @Operation(summary = "Ask the donor to let assets of a grant leave {grantId, purpose DISPOSAL|TRANSFER|HANDOVER|OTHER, assetIds, requestedOn?, note?}")
    public ResponseEntity<ApiResponse<DonorApprovalService.ApprovalView>> requestApproval(@RequestBody DonorApprovalService.RequestIn request) {
        return new ResponseEntity<>(ApiResponse.success("Approval requested", HttpStatus.CREATED, approvals.request(request)), HttpStatus.CREATED);
    }

    @PostMapping("/ngo/donor-approvals/{id}/decision")
    @PreAuthorize("@access.can('DISPOSAL_APPROVE')")
    @Operation(summary = "Record the donor's answer {version, outcome APPROVED|REFUSED, approverName, decidedOn? (today), reference (approved), note?}")
    public ResponseEntity<ApiResponse<DonorApprovalService.ApprovalView>> decide(@PathVariable UUID id, @RequestBody DonorApprovalService.DecisionIn request) {
        return ResponseEntity.ok(ApiResponse.success("Answer recorded", HttpStatus.OK, approvals.decide(id, request)));
    }

    @PostMapping("/ngo/donor-approvals/{id}/withdraw")
    @PreAuthorize("@access.can('DISPOSAL_REQUEST')")
    @Operation(summary = "Withdraw a request or an approval recorded by mistake {version, reason}: its assets are held again")
    public ResponseEntity<ApiResponse<DonorApprovalService.ApprovalView>> withdraw(@PathVariable UUID id, @RequestBody DonorApprovalService.WithdrawIn request) {
        return ResponseEntity.ok(ApiResponse.success("Withdrawn", HttpStatus.OK, approvals.withdraw(id, request)));
    }

    // ---- project handovers

    @GetMapping("/ngo/handovers")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Project handovers (?status=DRAFT|COMPLETED|CANCELLED&grantId=&q=&branchId=&sector=&page=&size=), newest first; with the "
            + "sector switcher, those holding assets of that sector")
    public ResponseEntity<ApiResponse<HandoverService.HandoverList>> handovers(@RequestParam(required = false) ProjectHandover.@Nullable Status status,
                                                                              @RequestParam(required = false) @Nullable UUID grantId,
                                                                              @RequestParam(required = false) @Nullable String q,
                                                                              @RequestParam(required = false) @Nullable UUID branchId,
                                                                              @RequestParam(required = false) @Nullable String sector,
                                                                              @RequestParam(defaultValue = "0") int page,
                                                                              @RequestParam(defaultValue = "25") int size) {
        HandoverService.HandoverList list = handovers.list(status, grantId, q, branchId, sector, Pagination.pageRequest(page, size, 200));
        return truncated(list.truncated()).body(ApiResponse.success("Handovers retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/ngo/handovers/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A handover with its assets; ready: a draft that can be completed now")
    public ResponseEntity<ApiResponse<HandoverService.HandoverView>> handover(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Handover retrieved successfully", HttpStatus.OK, handovers.get(id)));
    }

    @PostMapping("/ngo/handovers")
    @PreAuthorize("@access.can('DISPOSAL_REQUEST')")
    @Operation(summary = "Draft a handover {branchId, grantId?, recipientType COMMUNITY|GOVERNMENT|PARTNER|BENEFICIARY|OTHER, recipientName, "
            + "recipientContact?, plannedOn?, note?, items [{assetId, condition?, note?}]}: it holds its assets")
    public ResponseEntity<ApiResponse<HandoverService.HandoverView>> createHandover(@RequestBody HandoverService.HandoverIn request) {
        return new ResponseEntity<>(ApiResponse.success("Handover drafted", HttpStatus.CREATED, handovers.create(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/ngo/handovers/{id}")
    @PreAuthorize("@access.can('DISPOSAL_REQUEST')")
    @Operation(summary = "Change a draft {version, grantId?, recipientType?, recipientName?, recipientContact?, plannedOn?, note?, items? (replaces), "
            + "clear? [grantId, recipientContact, plannedOn, note]}")
    public ResponseEntity<ApiResponse<HandoverService.HandoverView>> changeHandover(@PathVariable UUID id,
                                                                                   @RequestBody HandoverService.HandoverChangeIn request) {
        return ResponseEntity.ok(ApiResponse.success("Handover updated", HttpStatus.OK, handovers.change(id, request)));
    }

    @PostMapping("/ngo/handovers/{id}/complete")
    @PreAuthorize("@access.can('DISPOSAL_EXECUTE')")
    @Operation(summary = "Hand the assets over {version, handedOn? (today), signedByName, signedByRole?, witnessName?, note?}: they leave the register")
    public ResponseEntity<ApiResponse<HandoverService.HandoverView>> completeHandover(@PathVariable UUID id,
                                                                                     @RequestBody HandoverService.CompleteIn request) {
        return ResponseEntity.ok(ApiResponse.success("Handed over", HttpStatus.OK, handovers.complete(id, request)));
    }

    @PostMapping("/ngo/handovers/{id}/cancel")
    @PreAuthorize("@access.can('DISPOSAL_REQUEST')")
    @Operation(summary = "Cancel a draft {version, reason}: its assets are free again")
    public ResponseEntity<ApiResponse<HandoverService.HandoverView>> cancelHandover(@PathVariable UUID id, @RequestBody HandoverService.CancelIn request) {
        return ResponseEntity.ok(ApiResponse.success("Handover cancelled", HttpStatus.OK, handovers.cancel(id, request)));
    }

    @GetMapping(value = "/ngo/handovers/{id}/certificate", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The handover certificate (PDF) of a completed handover (?disposition=inline)")
    public ResponseEntity<byte[]> certificate(@PathVariable UUID id, @RequestParam(required = false) @Nullable String disposition) {
        HandoverService.Pdf pdf = handovers.certificate(id);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_PDF);
        headers.setContentDisposition(("inline".equalsIgnoreCase(disposition) ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(pdf.fileName()).build());
        headers.setCacheControl("no-store");
        return new ResponseEntity<>(pdf.bytes(), headers, HttpStatus.OK);
    }

    private static ResponseEntity.BodyBuilder truncated(boolean cut) {
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        if (cut) ok.header(TRUNCATED, "true");
        return ok;
    }
}
