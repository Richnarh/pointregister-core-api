package com.pointregister.privacy.api;

import com.pointregister.platform.PlatformGuard;
import com.pointregister.privacy.application.PlatformLegalService;
import com.pointregister.privacy.application.PlatformPrivacyService;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/** The platform console's legal documents, privacy requests and security incidents (platform staff only). */
@RestController
@NullMarked
@Tag(name = "Platform privacy")
@RequestMapping("/platform")
public class PlatformPrivacyController {
    private final PlatformLegalService legal;
    private final PlatformPrivacyService privacy;

    public PlatformPrivacyController(PlatformLegalService legal, PlatformPrivacyService privacy) {
        this.legal = legal;
        this.privacy = privacy;
    }

    // ---- legal documents

    @GetMapping("/legal")
    @Operation(summary = "Every version of every legal document, drafts too, without the text")
    public ResponseEntity<ApiResponse<List<PlatformLegalService.LegalRow>>> legalList() {
        return ResponseEntity.ok(ApiResponse.success("Legal documents retrieved", HttpStatus.OK, legal.list()));
    }

    @GetMapping("/legal/{type}/versions/{version}")
    @Operation(summary = "One version with its text")
    public ResponseEntity<ApiResponse<PlatformLegalService.LegalRow>> legalGet(@PathVariable String type, @PathVariable String version) {
        return ResponseEntity.ok(ApiResponse.success("Legal document retrieved", HttpStatus.OK, legal.get(type, version)));
    }

    @PostMapping("/legal/{type}/drafts")
    @Operation(summary = "Draft a version {effectiveAt, requiresAcceptance, summary, bodyMd}; named after its effective date")
    public ResponseEntity<ApiResponse<PlatformLegalService.LegalRow>> legalDraft(@PathVariable String type,
            @RequestBody(required = false) PlatformLegalService.@Nullable NewDraft request, HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Draft saved", HttpStatus.CREATED,
                legal.createDraft(PlatformGuard.admin(http), type, request, http)));
    }

    @PatchMapping("/legal/{type}/versions/{version}")
    @Operation(summary = "Change a draft {requiresAcceptance?, summary?, bodyMd?, lockVersion}")
    public ResponseEntity<ApiResponse<PlatformLegalService.LegalRow>> legalUpdate(@PathVariable String type, @PathVariable String version,
            @RequestBody(required = false) PlatformLegalService.@Nullable DraftPatch request, HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Draft saved", HttpStatus.OK,
                legal.updateDraft(PlatformGuard.admin(http), type, version, request, http)));
    }

    @PostMapping("/legal/{type}/versions/{version}/publish")
    @Operation(summary = "Publish a draft {lockVersion}; final from then on")
    public ResponseEntity<ApiResponse<PlatformLegalService.LegalRow>> legalPublish(@PathVariable String type, @PathVariable String version,
            @RequestBody(required = false) PlatformLegalService.@Nullable PublishRequest request, HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Published", HttpStatus.OK,
                legal.publish(PlatformGuard.admin(http), type, version, request, http)));
    }

    @DeleteMapping("/legal/{type}/versions/{version}")
    @Operation(summary = "Throw a draft away (?lockVersion=)")
    public ResponseEntity<ApiResponse<Void>> legalDelete(@PathVariable String type, @PathVariable String version,
            @RequestParam(required = false) @Nullable Long lockVersion, HttpServletRequest http) {
        legal.deleteDraft(PlatformGuard.admin(http), type, version, lockVersion, http);
        return ResponseEntity.ok(ApiResponse.success("Draft deleted", HttpStatus.OK, null));
    }

    // ---- privacy requests

    @GetMapping("/account-requests")
    @Operation(summary = "People's requests about their account data: status open (default), closed or all")
    public ResponseEntity<ApiResponse<List<PlatformPrivacyService.AccountRequestRow>>> accountRequests(
            @RequestParam(required = false) @Nullable String status) {
        return ResponseEntity.ok(ApiResponse.success("Requests retrieved", HttpStatus.OK, privacy.accountRequests(status)));
    }

    @PatchMapping("/account-requests/{id}")
    @Operation(summary = "Move a request on or close it {status?, outcome?, version}; closing emails the person")
    public ResponseEntity<ApiResponse<PlatformPrivacyService.AccountRequestRow>> updateAccountRequest(@PathVariable UUID id,
            @RequestBody(required = false) PlatformPrivacyService.@Nullable AccountRequestPatch request, HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Request saved", HttpStatus.OK,
                privacy.updateAccountRequest(PlatformGuard.admin(http), id, request, http)));
    }

    @GetMapping("/data-requests/overdue")
    @Operation(summary = "Organisations' data requests past their due date (which and how late only)")
    public ResponseEntity<ApiResponse<List<PlatformPrivacyService.OverdueRequest>>> overdue() {
        return ResponseEntity.ok(ApiResponse.success("Overdue requests retrieved", HttpStatus.OK, privacy.overdueDataRequests()));
    }

    // ---- security incidents

    @GetMapping("/incidents")
    @Operation(summary = "Security incidents, newest first")
    public ResponseEntity<ApiResponse<List<PlatformPrivacyService.IncidentRow>>> incidents() {
        return ResponseEntity.ok(ApiResponse.success("Incidents retrieved", HttpStatus.OK, privacy.incidents()));
    }

    @GetMapping("/incidents/notice-templates")
    @Operation(summary = "Starting wording of the notices to the DPC, customers and individuals")
    public ResponseEntity<ApiResponse<List<PlatformPrivacyService.NoticeTemplate>>> templates() {
        return ResponseEntity.ok(ApiResponse.success("Templates retrieved", HttpStatus.OK, privacy.templates()));
    }

    @PostMapping("/incidents")
    @Operation(summary = "Record an incident {title, foundAt, description, dataAffected?, affectedOrgs?, peopleAffected?}")
    public ResponseEntity<ApiResponse<PlatformPrivacyService.IncidentRow>> createIncident(
            @RequestBody(required = false) PlatformPrivacyService.@Nullable NewIncident request, HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Incident recorded", HttpStatus.CREATED,
                privacy.createIncident(PlatformGuard.admin(http), request, http)));
    }

    @GetMapping("/incidents/{id}")
    @Operation(summary = "One incident with its notices")
    public ResponseEntity<ApiResponse<PlatformPrivacyService.IncidentRow>> incident(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Incident retrieved", HttpStatus.OK, privacy.incident(id)));
    }

    @PatchMapping("/incidents/{id}")
    @Operation(summary = "Update an incident (only what is sent) {..., status?, confirmedAt?, lockVersion}")
    public ResponseEntity<ApiResponse<PlatformPrivacyService.IncidentRow>> updateIncident(@PathVariable UUID id,
            @RequestBody(required = false) PlatformPrivacyService.@Nullable IncidentPatch request, HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Incident saved", HttpStatus.OK,
                privacy.updateIncident(PlatformGuard.admin(http), id, request, http)));
    }

    @PostMapping("/incidents/{id}/notices")
    @Operation(summary = "Send and record a notice {audience: DPC|CUSTOMER|INDIVIDUAL, organisationIds?, recipient?, subject, body}")
    public ResponseEntity<ApiResponse<PlatformPrivacyService.IncidentRow>> notice(@PathVariable UUID id,
            @RequestBody(required = false) PlatformPrivacyService.@Nullable NoticeRequest request, HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Notice sent", HttpStatus.OK,
                privacy.sendNotice(PlatformGuard.admin(http), id, request, http)));
    }
}
