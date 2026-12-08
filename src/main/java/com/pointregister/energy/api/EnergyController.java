package com.pointregister.energy.api;

import com.pointregister.energy.application.CertificateService;
import com.pointregister.energy.application.EnergyRules;
import com.pointregister.energy.application.HseService;
import com.pointregister.factory.Pagination;
import com.pointregister.inspection.application.InspectionService;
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
 * The Energy, Oil and Gas pack: the certificates each asset holds and their renewals (CERTIFICATES), and HSE rounds,
 * their inspections and corrective actions (HSE_INSPECTIONS). Each answers 404 FEATURE_NOT_ENABLED to an organisation
 * whose sectors do not include it.
 */
@RestController
@NullMarked
@Tag(name = "Energy")
public class EnergyController {
    /** Set when a list or summary stopped at its cap, as the other packs do. */
    static final String TRUNCATED = "X-Result-Truncated";
    private final CertificateService certificates;
    private final HseService hse;

    public EnergyController(CertificateService certificates, HseService hse) {
        this.certificates = certificates;
        this.hse = hse;
    }

    // ---- certificates

    @GetMapping("/energy/certificates")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Certificates (?kind=NPA_LICENCE|EPA_PERMIT|PRESSURE_TEST|CALIBRATION|FIRE_CERTIFICATE|INSURANCE|OTHER&"
            + "state=VALID|EXPIRING|EXPIRED|NO_EXPIRY|REPLACED&assetId=&q=&history=false&branchId=&sector=&page=&size=); EXPIRING: within 60 days")
    public ResponseEntity<ApiResponse<CertificateService.CertificateList>> certificates(
            @RequestParam(required = false) EnergyRules.@Nullable Kind kind,
            @RequestParam(required = false) EnergyRules.@Nullable CertificateState state,
            @RequestParam(required = false) @Nullable UUID assetId,
            @RequestParam(required = false) @Nullable String q,
            @RequestParam(defaultValue = "false") boolean history,
            @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @Nullable String sector,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(ApiResponse.success("Certificates retrieved successfully", HttpStatus.OK,
                certificates.list(kind, state, assetId, q, history, branchId, sector, Pagination.pageRequest(page, size, 200))));
    }

    @GetMapping("/energy/certificates/summary")
    @PreAuthorize("@access.can('REPORT_VIEW')")
    @Operation(summary = "The current certificates by kind and state (?branchId=&sector=)")
    public ResponseEntity<ApiResponse<CertificateService.Summary>> certificateSummary(@RequestParam(required = false) @Nullable UUID branchId,
                                                                                     @RequestParam(required = false) @Nullable String sector) {
        CertificateService.Summary summary = certificates.summary(branchId, sector);
        return truncated(summary.truncated()).body(ApiResponse.success("Summary retrieved successfully", HttpStatus.OK, summary));
    }

    @GetMapping("/energy/certificates/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A certificate")
    public ResponseEntity<ApiResponse<CertificateService.CertificateView>> certificate(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Certificate retrieved successfully", HttpStatus.OK, certificates.get(id)));
    }

    @PostMapping("/energy/certificates")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Record a certificate {assetId, kind, title? (OTHER), number?, issuer?, issuedOn?, expiresOn?, note?}: it replaces the asset's "
            + "current one of its kind, and its expiry goes to the asset's tracked date")
    public ResponseEntity<ApiResponse<CertificateService.CertificateView>> recordCertificate(@RequestBody CertificateService.RecordIn request) {
        return new ResponseEntity<>(ApiResponse.success("Certificate recorded", HttpStatus.CREATED, certificates.record(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/energy/certificates/{id}")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Correct a current certificate {version, title?, number?, issuer?, issuedOn?, expiresOn?, clearExpiry?, note?, "
            + "clear? [title (not of OTHER), number, issuer, note]}")
    public ResponseEntity<ApiResponse<CertificateService.CertificateView>> changeCertificate(@PathVariable UUID id,
                                                                                            @RequestBody CertificateService.ChangeIn request) {
        return ResponseEntity.ok(ApiResponse.success("Certificate updated", HttpStatus.OK, certificates.change(id, request)));
    }

    // ---- HSE rounds

    @GetMapping("/energy/hse/rounds")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "HSE rounds (?state=OK|DUE|OVERDUE|PAUSED&q=&branchId=&sector=), the soonest due first, with how many are in each state")
    public ResponseEntity<ApiResponse<HseService.RoundList>> rounds(@RequestParam(required = false) EnergyRules.@Nullable RoundState state,
                                                                   @RequestParam(required = false) @Nullable String q,
                                                                   @RequestParam(required = false) @Nullable UUID branchId,
                                                                   @RequestParam(required = false) @Nullable String sector) {
        HseService.RoundList rounds = hse.rounds(state, q, branchId, sector);
        return truncated(rounds.truncated()).body(ApiResponse.success("Rounds retrieved successfully", HttpStatus.OK, rounds));
    }

    @GetMapping("/energy/hse/rounds/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "An HSE round, when it is next due and its last inspection")
    public ResponseEntity<ApiResponse<HseService.RoundView>> round(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Round retrieved successfully", HttpStatus.OK, hse.round(id)));
    }

    @PostMapping("/energy/hse/rounds")
    @PreAuthorize("@access.can('INSPECTION_MANAGE')")
    @Operation(summary = "Set up an HSE round {assetId | locationId, templateId (an HSE checklist), everyDays, name?, startsOn?, note?}")
    public ResponseEntity<ApiResponse<HseService.RoundView>> createRound(@RequestBody HseService.RoundIn request) {
        return new ResponseEntity<>(ApiResponse.success("Round set up", HttpStatus.CREATED, hse.createRound(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/energy/hse/rounds/{id}")
    @PreAuthorize("@access.can('INSPECTION_MANAGE')")
    @Operation(summary = "Change a round {version, name?, everyDays?, startsOn?, active?, note?, clearNote?}")
    public ResponseEntity<ApiResponse<HseService.RoundView>> changeRound(@PathVariable UUID id, @RequestBody HseService.RoundChangeIn request) {
        return ResponseEntity.ok(ApiResponse.success("Round updated", HttpStatus.OK, hse.changeRound(id, request)));
    }

    @PostMapping("/energy/hse/rounds/{id}/start")
    @PreAuthorize("@access.can('INSPECTION_PERFORM')")
    @Operation(summary = "Begin the round's inspection (answer and complete it through /inspections)")
    public ResponseEntity<ApiResponse<InspectionService.InspectionView>> startRound(@PathVariable UUID id) {
        return new ResponseEntity<>(ApiResponse.success("Inspection begun", HttpStatus.CREATED, hse.start(id)), HttpStatus.CREATED);
    }

    // ---- corrective actions

    @GetMapping("/energy/hse/actions")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Corrective actions (?state=OPEN|OVERDUE|DONE|CANCELLED&severity=LOW|MEDIUM|HIGH|CRITICAL&assetId=&locationId=&inspectionId=&q=&branchId=&"
            + "sector=&page=&size=), open ones first by due date")
    public ResponseEntity<ApiResponse<HseService.ActionList>> actions(@RequestParam(required = false) EnergyRules.@Nullable ActionState state,
                                                                     @RequestParam(required = false) EnergyRules.@Nullable Severity severity,
                                                                     @RequestParam(required = false) @Nullable UUID assetId,
                                                                     @RequestParam(required = false) @Nullable UUID locationId,
                                                                     @RequestParam(required = false) @Nullable UUID inspectionId,
                                                                     @RequestParam(required = false) @Nullable String q,
                                                                     @RequestParam(required = false) @Nullable UUID branchId,
                                                                     @RequestParam(required = false) @Nullable String sector,
                                                                     @RequestParam(defaultValue = "0") int page,
                                                                     @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(ApiResponse.success("Actions retrieved successfully", HttpStatus.OK,
                hse.actions(state, severity, assetId, locationId, inspectionId, q, branchId, sector, Pagination.pageRequest(page, size, 200))));
    }

    @GetMapping("/energy/hse/actions/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A corrective action")
    public ResponseEntity<ApiResponse<HseService.ActionView>> action(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Action retrieved successfully", HttpStatus.OK, hse.action(id)));
    }

    @PostMapping("/energy/hse/actions")
    @PreAuthorize("@access.can('INSPECTION_PERFORM')")
    @Operation(summary = "Raise a corrective action {assetId | locationId | branchId, title, severity? (MEDIUM), ownerMembershipId?, ownerName?, "
            + "dueOn? (by severity), note?}")
    public ResponseEntity<ApiResponse<HseService.ActionView>> createAction(@RequestBody HseService.ActionIn request) {
        return new ResponseEntity<>(ApiResponse.success("Action raised", HttpStatus.CREATED, hse.createAction(request)), HttpStatus.CREATED);
    }

    @PostMapping("/energy/hse/actions/from-inspection/{inspectionId}")
    @PreAuthorize("@access.can('INSPECTION_PERFORM')")
    @Operation(summary = "Raise an action for each failed item of a completed inspection not actioned yet {severity? (HIGH), ownerMembershipId?, "
            + "ownerName?, dueOn?}")
    public ResponseEntity<ApiResponse<List<HseService.ActionView>>> fromInspection(@PathVariable UUID inspectionId,
                                                                                  @RequestBody(required = false) HseService.@Nullable FromInspectionIn request) {
        return new ResponseEntity<>(ApiResponse.success("Actions raised", HttpStatus.CREATED, hse.fromInspection(inspectionId, request)),
                HttpStatus.CREATED);
    }

    @PatchMapping("/energy/hse/actions/{id}")
    @PreAuthorize("@access.can('INSPECTION_PERFORM')")
    @Operation(summary = "Change an open action {version, title?, severity?, ownerMembershipId? (takes their name unless one is sent), "
            + "ownerName? (alone: an owner who is not a member), clearOwner?, dueOn?, note?, clearNote?}")
    public ResponseEntity<ApiResponse<HseService.ActionView>> changeAction(@PathVariable UUID id, @RequestBody HseService.ActionChangeIn request) {
        return ResponseEntity.ok(ApiResponse.success("Action updated", HttpStatus.OK, hse.changeAction(id, request)));
    }

    @PostMapping("/energy/hse/actions/{id}/close")
    @PreAuthorize("@access.can('INSPECTION_PERFORM')")
    @Operation(summary = "Close an action {version, outcome DONE|CANCELLED, note? (a reason to cancel)}")
    public ResponseEntity<ApiResponse<HseService.ActionView>> closeAction(@PathVariable UUID id, @RequestBody HseService.CloseIn request) {
        return ResponseEntity.ok(ApiResponse.success("Action closed", HttpStatus.OK, hse.close(id, request)));
    }

    @GetMapping("/energy/hse/summary")
    @PreAuthorize("@access.can('REPORT_VIEW')")
    @Operation(summary = "Rounds by state, open actions by severity, and the last 90 days' HSE inspections, by branch (?branchId=&sector=)")
    public ResponseEntity<ApiResponse<HseService.Summary>> hseSummary(@RequestParam(required = false) @Nullable UUID branchId,
                                                                     @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Summary retrieved successfully", HttpStatus.OK, hse.summary(branchId, sector)));
    }

    private static ResponseEntity.BodyBuilder truncated(boolean cut) {
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        if (cut) ok.header(TRUNCATED, "true");
        return ok;
    }
}
