package com.pointregister.business.api;

import com.pointregister.business.application.BusinessRules;
import com.pointregister.business.application.ClearanceService;
import com.pointregister.business.application.InsuranceService;
import com.pointregister.business.application.RequestService;
import com.pointregister.business.domain.EquipmentRequest;
import com.pointregister.business.domain.InsuranceClaim;
import com.pointregister.business.domain.InsurancePolicy;
import com.pointregister.business.domain.LeaverClearance;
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
import java.util.List;
import java.util.UUID;

/**
 * The General Business pack: equipment requests (EQUIPMENT_REQUESTS), insurance policies and claims (INSURANCE) and
 * leavers' clearance (LEAVER_CLEARANCE). Each answers 404 FEATURE_NOT_ENABLED to an organisation whose sectors do not
 * include it. Lists take the branch and sector switchers ({@code ?branchId=&sector=}).
 */
@RestController
@NullMarked
@Tag(name = "General Business")
public class BusinessController {
    private final RequestService requests;
    private final InsuranceService insurance;
    private final ClearanceService clearances;

    public BusinessController(RequestService requests, InsuranceService insurance, ClearanceService clearances) {
        this.requests = requests;
        this.insurance = insurance;
        this.clearances = clearances;
    }

    // ---- equipment requests

    @GetMapping("/business/requests")
    @PreAuthorize("@access.can('REQUEST_SUBMIT')")
    @Operation(summary = "Equipment requests (?status=&branchId=&sector=&mine=&overdue=&q= number or item), newest first; one's own only without "
            + "REQUEST_APPROVE; counts by status, open, overdue, average days to fulfil")
    public ResponseEntity<ApiResponse<RequestService.Requests>> requests(
            @RequestParam(required = false) EquipmentRequest.@Nullable Status status, @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @Nullable String sector, @RequestParam(defaultValue = "false") boolean mine,
            @RequestParam(defaultValue = "false") boolean overdue, @RequestParam(required = false) @Nullable String q) {
        RequestService.Requests list = requests.list(status, branchId, sector, mine, overdue, q);
        return listed(list.truncated()).body(ApiResponse.success("Requests retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/business/requests/{id}")
    @PreAuthorize("@access.can('REQUEST_SUBMIT')")
    @Operation(summary = "An equipment request with the assets issued on it")
    public ResponseEntity<ApiResponse<RequestService.RequestView>> request(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Request retrieved successfully", HttpStatus.OK, requests.get(id)));
    }

    @PostMapping("/business/requests")
    @PreAuthorize("@access.can('REQUEST_SUBMIT')")
    @Operation(summary = "Ask for equipment {item, quantity? (1-50), categoryId?, branchId? (default one's home branch), reason?, neededBy?, "
            + "priority? LOW|NORMAL|URGENT}")
    public ResponseEntity<ApiResponse<RequestService.RequestView>> createRequest(@RequestBody RequestService.RequestIn request) {
        return new ResponseEntity<>(ApiResponse.success("Request submitted", HttpStatus.CREATED, requests.create(request)), HttpStatus.CREATED);
    }

    @PostMapping("/business/requests/{id}/approve")
    @PreAuthorize("@access.can('REQUEST_APPROVE')")
    @Operation(summary = "Approve a submitted request {version, note?}")
    public ResponseEntity<ApiResponse<RequestService.RequestView>> approve(@PathVariable UUID id, @RequestBody RequestService.Decision request) {
        return ResponseEntity.ok(ApiResponse.success("Request approved", HttpStatus.OK, requests.approve(id, request)));
    }

    @PostMapping("/business/requests/{id}/decline")
    @PreAuthorize("@access.can('REQUEST_APPROVE')")
    @Operation(summary = "Decline a submitted request {version, note}")
    public ResponseEntity<ApiResponse<RequestService.RequestView>> decline(@PathVariable UUID id, @RequestBody RequestService.Decision request) {
        return ResponseEntity.ok(ApiResponse.success("Request declined", HttpStatus.OK, requests.decline(id, request)));
    }

    @PostMapping("/business/requests/{id}/order")
    @PreAuthorize("@access.can('REQUEST_APPROVE')")
    @Operation(summary = "Record that an approved request's equipment was ordered {version, orderedOn?, expectedOn?, note?}")
    public ResponseEntity<ApiResponse<RequestService.RequestView>> order(@PathVariable UUID id, @RequestBody RequestService.OrderIn request) {
        return ResponseEntity.ok(ApiResponse.success("Order recorded", HttpStatus.OK, requests.order(id, request)));
    }

    @PostMapping("/business/requests/{id}/cancel")
    @PreAuthorize("@access.can('REQUEST_SUBMIT')")
    @Operation(summary = "Cancel an open request (the requester or an approver) {version, note?}")
    public ResponseEntity<ApiResponse<RequestService.RequestView>> cancelRequest(@PathVariable UUID id, @RequestBody RequestService.Decision request) {
        return ResponseEntity.ok(ApiResponse.success("Request cancelled", HttpStatus.OK, requests.cancel(id, request)));
    }

    @GetMapping("/business/requests/{id}/candidates")
    @PreAuthorize("@access.can('REQUEST_APPROVE')")
    @Operation(summary = "Assets in store with nobody, in the request's branch and below and its category and below (?q=), at most 50")
    public ResponseEntity<ApiResponse<List<RequestService.Candidate>>> candidates(@PathVariable UUID id, @RequestParam(required = false) @Nullable String q) {
        return ResponseEntity.ok(ApiResponse.success("Candidates retrieved successfully", HttpStatus.OK, requests.candidates(id, q)));
    }

    @PostMapping("/business/requests/{id}/issue")
    @PreAuthorize("@access.can('REQUEST_APPROVE')")
    @Operation(summary = "Issue assets to the requester {version, assetIds, condition?, note?}: assigned to them; FULFILLED once all are issued")
    public ResponseEntity<ApiResponse<RequestService.RequestView>> issue(@PathVariable UUID id, @RequestBody RequestService.IssueIn request) {
        return ResponseEntity.ok(ApiResponse.success("Assets issued", HttpStatus.OK, requests.issue(id, request)));
    }

    // ---- insurance

    @GetMapping("/business/insurance/summary")
    @PreAuthorize("@access.can('INSURANCE_VIEW')")
    @Operation(summary = "Insurance at a glance (?branchId=&sector=): policies by status, premiums and sums insured in force, renewals due "
            + "within 60 days, assets covered and not, open claims, settled this year")
    public ResponseEntity<ApiResponse<InsuranceService.Summary>> insuranceSummary(@RequestParam(required = false) @Nullable UUID branchId,
                                                                                 @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Summary retrieved successfully", HttpStatus.OK, insurance.summary(branchId, sector)));
    }

    @GetMapping("/business/insurance/uncovered")
    @PreAuthorize("@access.can('INSURANCE_VIEW')")
    @Operation(summary = "Assets with no cover today (?branchId=&sector=&categoryId=&minValue=), costliest first")
    public ResponseEntity<ApiResponse<InsuranceService.Uncovered>> uncovered(
            @RequestParam(required = false) @Nullable UUID branchId, @RequestParam(required = false) @Nullable String sector,
            @RequestParam(required = false) @Nullable UUID categoryId, @RequestParam(required = false) @Nullable BigDecimal minValue) {
        InsuranceService.Uncovered list = insurance.uncovered(branchId, sector, categoryId, minValue);
        return listed(list.truncated()).body(ApiResponse.success("Uncovered assets retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/business/assets/{assetId}/insurance")
    @PreAuthorize("@access.can('INSURANCE_VIEW')")
    @Operation(summary = "An asset's insurance: covered today, its policies and claims")
    public ResponseEntity<ApiResponse<InsuranceService.AssetCover>> assetCover(@PathVariable UUID assetId) {
        return ResponseEntity.ok(ApiResponse.success("Cover retrieved successfully", HttpStatus.OK, insurance.assetCover(assetId)));
    }

    @GetMapping("/business/policies")
    @PreAuthorize("@access.can('INSURANCE_VIEW')")
    @Operation(summary = "Insurance policies (?status=UPCOMING|ACTIVE|EXPIRING|EXPIRED|CANCELLED&kind=&branchId=&sector=&q=), soonest ending first")
    public ResponseEntity<ApiResponse<InsuranceService.Policies>> policies(
            @RequestParam(required = false) BusinessRules.@Nullable PolicyStatus status, @RequestParam(required = false) InsurancePolicy.@Nullable Kind kind,
            @RequestParam(required = false) @Nullable UUID branchId, @RequestParam(required = false) @Nullable String sector,
            @RequestParam(required = false) @Nullable String q) {
        InsuranceService.Policies list = insurance.policies(status, kind, branchId, sector, q);
        return listed(list.truncated()).body(ApiResponse.success("Policies retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/business/policies/{id}")
    @PreAuthorize("@access.can('INSURANCE_VIEW')")
    @Operation(summary = "A policy with its covered assets and claims in reach")
    public ResponseEntity<ApiResponse<InsuranceService.PolicyView>> policy(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Policy retrieved successfully", HttpStatus.OK, insurance.policy(id)));
    }

    @PostMapping("/business/policies")
    @PreAuthorize("@access.can('INSURANCE_MANAGE')")
    @Operation(summary = "A policy {policyNumber, insurer, broker?, kind, startsOn, endsOn, sumInsured?, premium?, excess?, currency? (GHS), note?}")
    public ResponseEntity<ApiResponse<InsuranceService.PolicyView>> createPolicy(@RequestBody InsuranceService.PolicyIn request) {
        return new ResponseEntity<>(ApiResponse.success("Policy saved", HttpStatus.CREATED, insurance.createPolicy(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/business/policies/{id}")
    @PreAuthorize("@access.can('INSURANCE_MANAGE')")
    @Operation(summary = "Change a policy {version, ...the fields of a new one}; \"\" empties the broker or the note")
    public ResponseEntity<ApiResponse<InsuranceService.PolicyView>> updatePolicy(@PathVariable UUID id, @RequestBody InsuranceService.PolicyChange request) {
        return ResponseEntity.ok(ApiResponse.success("Policy saved", HttpStatus.OK, insurance.updatePolicy(id, request)));
    }

    @PostMapping("/business/policies/{id}/cancel")
    @PreAuthorize("@access.can('INSURANCE_MANAGE')")
    @Operation(summary = "Cancel a policy {version, cancelledOn? (today), reason}")
    public ResponseEntity<ApiResponse<InsuranceService.PolicyView>> cancelPolicy(@PathVariable UUID id, @RequestBody InsuranceService.CancelIn request) {
        return ResponseEntity.ok(ApiResponse.success("Policy cancelled", HttpStatus.OK, insurance.cancelPolicy(id, request)));
    }

    @PostMapping("/business/policies/{id}/renew")
    @PreAuthorize("@access.can('INSURANCE_MANAGE')")
    @Operation(summary = "Renew a policy {version, policyNumber?, startsOn?, endsOn?, sumInsured?, premium?, excess?, note?, carryAssets? (true)}: "
            + "the next period's policy")
    public ResponseEntity<ApiResponse<InsuranceService.PolicyView>> renew(@PathVariable UUID id, @RequestBody InsuranceService.RenewIn request) {
        return new ResponseEntity<>(ApiResponse.success("Policy renewed", HttpStatus.CREATED, insurance.renew(id, request)), HttpStatus.CREATED);
    }

    @PostMapping("/business/policies/{id}/assets")
    @PreAuthorize("@access.can('INSURANCE_MANAGE')")
    @Operation(summary = "Cover assets {version, assetIds, sumInsured? (each)}")
    public ResponseEntity<ApiResponse<InsuranceService.PolicyView>> addAssets(@PathVariable UUID id, @RequestBody InsuranceService.AssetsIn request) {
        return ResponseEntity.ok(ApiResponse.success("Assets covered", HttpStatus.OK, insurance.addAssets(id, request)));
    }

    @DeleteMapping("/business/policies/{id}/assets/{assetId}")
    @PreAuthorize("@access.can('INSURANCE_MANAGE')")
    @Operation(summary = "Take an asset off a policy (?version= the policy's)")
    public ResponseEntity<ApiResponse<InsuranceService.PolicyView>> removeAsset(@PathVariable UUID id, @PathVariable UUID assetId,
                                                                                @RequestParam(required = false) @Nullable Long version) {
        return ResponseEntity.ok(ApiResponse.success("Asset taken off the policy", HttpStatus.OK, insurance.removeAsset(id, assetId, version)));
    }

    @GetMapping("/business/claims")
    @PreAuthorize("@access.can('INSURANCE_VIEW')")
    @Operation(summary = "Insurance claims (?status=&policyId=&assetId=&branchId=&sector=&from=&to= lodged), newest first; counts by status, "
            + "open amounts and settled by currency")
    public ResponseEntity<ApiResponse<InsuranceService.Claims>> claims(
            @RequestParam(required = false) InsuranceClaim.@Nullable Status status, @RequestParam(required = false) @Nullable UUID policyId,
            @RequestParam(required = false) @Nullable UUID assetId, @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @Nullable String sector,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to) {
        InsuranceService.Claims list = insurance.claims(status, policyId, assetId, branchId, sector, from, to);
        return listed(list.truncated()).body(ApiResponse.success("Claims retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/business/claims/{id}")
    @PreAuthorize("@access.can('INSURANCE_VIEW')")
    @Operation(summary = "A claim")
    public ResponseEntity<ApiResponse<InsuranceService.ClaimView>> claim(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Claim retrieved successfully", HttpStatus.OK, insurance.claim(id)));
    }

    @PostMapping("/business/claims")
    @PreAuthorize("@access.can('INSURANCE_MANAGE')")
    @Operation(summary = "Lodge a claim {policyId, assetId (covered by it), incidentOn, kind DAMAGE|THEFT|LOSS|FIRE|ACCIDENT|OTHER, description, "
            + "amountClaimed, currency? (the policy's), policeReport?, lodgedOn? (today), insurerReference?, note?}")
    public ResponseEntity<ApiResponse<InsuranceService.ClaimView>> createClaim(@RequestBody InsuranceService.ClaimIn request) {
        return new ResponseEntity<>(ApiResponse.success("Claim lodged", HttpStatus.CREATED, insurance.createClaim(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/business/claims/{id}")
    @PreAuthorize("@access.can('INSURANCE_MANAGE')")
    @Operation(summary = "A claim's progress {version, status? UNDER_ASSESSMENT|APPROVED (approvedAmount)|REJECTED (rejectionReason)|SETTLED "
            + "(settledAmount?, settledOn?)|WITHDRAWN, amountClaimed?, insurerReference?, policeReport?, note?}")
    public ResponseEntity<ApiResponse<InsuranceService.ClaimView>> updateClaim(@PathVariable UUID id, @RequestBody InsuranceService.ClaimChange request) {
        return ResponseEntity.ok(ApiResponse.success("Claim saved", HttpStatus.OK, insurance.updateClaim(id, request)));
    }

    // ---- leaver clearance

    @GetMapping("/business/clearances")
    @PreAuthorize("@access.can('CLEARANCE_VIEW')")
    @Operation(summary = "Leavers' clearances (?status=OPEN|CLEARED|CANCELLED&overdue=true (open past the last day)&branchId=&sector=&q= number or "
            + "name), newest first")
    public ResponseEntity<ApiResponse<ClearanceService.Clearances>> clearances(
            @RequestParam(required = false) LeaverClearance.@Nullable Status status, @RequestParam(defaultValue = "false") boolean overdue,
            @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @Nullable String sector, @RequestParam(required = false) @Nullable String q) {
        ClearanceService.Clearances list = clearances.list(status, overdue, branchId, sector, q);
        return listed(list.truncated()).body(ApiResponse.success("Clearances retrieved successfully", HttpStatus.OK, list));
    }

    @GetMapping("/business/clearances/holdings")
    @PreAuthorize("@access.can('CLEARANCE_VIEW')")
    @Operation(summary = "What a member holds now (?membershipId=), before starting their clearance, and their open clearance if any")
    public ResponseEntity<ApiResponse<ClearanceService.Holdings>> holdings(@RequestParam(required = false) @Nullable UUID membershipId) {
        return ResponseEntity.ok(ApiResponse.success("Holdings retrieved successfully", HttpStatus.OK, clearances.holdings(membershipId)));
    }

    @GetMapping("/business/clearances/{id}")
    @PreAuthorize("@access.can('CLEARANCE_VIEW')")
    @Operation(summary = "A clearance with the leaver's assets in reach")
    public ResponseEntity<ApiResponse<ClearanceService.ClearanceView>> clearance(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Clearance retrieved successfully", HttpStatus.OK, clearances.get(id)));
    }

    @PostMapping("/business/clearances")
    @PreAuthorize("@access.can('CLEARANCE_MANAGE')")
    @Operation(summary = "Start a leaver's clearance {membershipId, lastDay, reason RESIGNED|CONTRACT_ENDED|RETIRED|DISMISSED|TRANSFERRED|OTHER, note?}")
    public ResponseEntity<ApiResponse<ClearanceService.ClearanceView>> startClearance(@RequestBody ClearanceService.StartIn request) {
        return new ResponseEntity<>(ApiResponse.success("Clearance started", HttpStatus.CREATED, clearances.start(request)), HttpStatus.CREATED);
    }

    @PostMapping("/business/clearances/{id}/items/{assetId}/resolve")
    @PreAuthorize("@access.can('CLEARANCE_MANAGE')")
    @Operation(summary = "Settle one of the leaver's assets {version (the clearance's), outcome RETURNED|REASSIGNED|LOST, condition?, "
            + "toMembershipId? (REASSIGNED), chargeAmount?, currency?, note?}")
    public ResponseEntity<ApiResponse<ClearanceService.ClearanceView>> resolve(@PathVariable UUID id, @PathVariable UUID assetId,
                                                                               @RequestBody ClearanceService.ResolveIn request) {
        return ResponseEntity.ok(ApiResponse.success("Asset settled", HttpStatus.OK, clearances.resolve(id, assetId, request)));
    }

    @PostMapping("/business/clearances/{id}/complete")
    @PreAuthorize("@access.can('CLEARANCE_MANAGE')")
    @Operation(summary = "Complete a clearance once every asset is settled {version, note?}")
    public ResponseEntity<ApiResponse<ClearanceService.ClearanceView>> complete(@PathVariable UUID id, @RequestBody ClearanceService.Decision request) {
        return ResponseEntity.ok(ApiResponse.success("Clearance completed", HttpStatus.OK, clearances.complete(id, request)));
    }

    @PostMapping("/business/clearances/{id}/cancel")
    @PreAuthorize("@access.can('CLEARANCE_MANAGE')")
    @Operation(summary = "Cancel an open clearance {version, note?}")
    public ResponseEntity<ApiResponse<ClearanceService.ClearanceView>> cancelClearance(@PathVariable UUID id, @RequestBody ClearanceService.Decision request) {
        return ResponseEntity.ok(ApiResponse.success("Clearance cancelled", HttpStatus.OK, clearances.cancel(id, request)));
    }

    @GetMapping(value = "/business/clearances/{id}/certificate", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize("@access.can('CLEARANCE_VIEW')")
    @Operation(summary = "The clearance certificate (PDF) of a completed clearance (?disposition=inline)")
    public ResponseEntity<byte[]> certificate(@PathVariable UUID id, @RequestParam(required = false) @Nullable String disposition) {
        ClearanceService.Pdf pdf = clearances.certificate(id);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_PDF);
        headers.setContentDisposition(("inline".equalsIgnoreCase(disposition) ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(pdf.fileName()).build());
        headers.setCacheControl("no-store");
        return new ResponseEntity<>(pdf.bytes(), headers, HttpStatus.OK);
    }

    /** {@code X-Result-Truncated: true} when a list stopped at its 5,000 rows. */
    private static ResponseEntity.BodyBuilder listed(boolean truncated) {
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        if (truncated) ok.header("X-Result-Truncated", "true");
        return ok;
    }
}
