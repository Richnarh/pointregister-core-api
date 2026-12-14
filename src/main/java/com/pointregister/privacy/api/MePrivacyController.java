package com.pointregister.privacy.api;

import com.pointregister.identity.application.AccountErasure;
import com.pointregister.privacy.application.AccountExports;
import com.pointregister.privacy.application.AccountRequests;
import com.pointregister.privacy.application.LegalAcceptances;
import com.pointregister.privacy.application.PrivacySettings;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/**
 * The signed-in person's own privacy: the legal documents to accept (the only routes open while acceptance is due),
 * product-news consent, a copy of their data, requests about it, and erasing the account.
 */
@RestController
@NullMarked
@Tag(name = "Me: privacy")
@RequestMapping("/me")
public class MePrivacyController {
    private final LegalAcceptances legal;
    private final PrivacySettings settings;
    private final AccountExports exports;
    private final AccountRequests requests;
    private final AccountErasure erasure;

    public MePrivacyController(LegalAcceptances legal, PrivacySettings settings, AccountExports exports, AccountRequests requests,
                               AccountErasure erasure) {
        this.legal = legal;
        this.settings = settings;
        this.exports = exports;
        this.requests = requests;
        this.erasure = erasure;
    }

    @GetMapping("/legal")
    @Operation(summary = "The legal documents to accept now (required) and coming changes (upcoming); owner: may accept for the organisation")
    public ResponseEntity<ApiResponse<LegalAcceptances.LegalStatus>> legal() {
        return ResponseEntity.ok(ApiResponse.success("Legal status retrieved", HttpStatus.OK, legal.status()));
    }

    @PostMapping("/legal/accept")
    @Operation(summary = "Accept documents {documents: [{type, version}], onBehalfOfOrganisation?}")
    public ResponseEntity<ApiResponse<LegalAcceptances.LegalStatus>> accept(
            @RequestBody(required = false) LegalAcceptances.@Nullable AcceptRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Accepted", HttpStatus.OK, legal.accept(request)));
    }

    @GetMapping("/privacy")
    @Operation(summary = "Privacy settings: product-news consent")
    public ResponseEntity<ApiResponse<PrivacySettings.PrivacyView>> privacy() {
        return ResponseEntity.ok(ApiResponse.success("Privacy settings retrieved", HttpStatus.OK, settings.mine()));
    }

    @PatchMapping("/privacy")
    @Operation(summary = "Change product-news consent {marketingConsent, version}")
    public ResponseEntity<ApiResponse<PrivacySettings.PrivacyView>> updatePrivacy(
            @RequestBody(required = false) PrivacySettings.@Nullable PrivacyPatch request) {
        return ResponseEntity.ok(ApiResponse.success("Privacy settings saved", HttpStatus.OK, settings.update(request)));
    }

    @GetMapping("/data-export")
    @Operation(summary = "Copies of my data made in the last week")
    public ResponseEntity<ApiResponse<List<AccountExports.ExportView>>> exportsList() {
        return ResponseEntity.ok(ApiResponse.success("Exports retrieved", HttpStatus.OK, exports.mine()));
    }

    @PostMapping("/data-export")
    @Operation(summary = "Make a copy of my data (a ZIP, kept 7 days; one a day)")
    public ResponseEntity<ApiResponse<AccountExports.ExportView>> export() {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Your copy is ready", HttpStatus.CREATED, exports.create()));
    }

    @GetMapping("/data-export/{id}/download")
    @Operation(summary = "A short-lived link to download a copy (410 EXPORT_EXPIRED after 7 days)")
    public ResponseEntity<ApiResponse<AccountExports.Download>> download(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Download ready", HttpStatus.OK, exports.download(id)));
    }

    @GetMapping("/data-requests")
    @Operation(summary = "My requests to Point Register about my data")
    public ResponseEntity<ApiResponse<List<AccountRequests.AccountRequestView>>> requests() {
        return ResponseEntity.ok(ApiResponse.success("Requests retrieved", HttpStatus.OK, requests.mine()));
    }

    @PostMapping("/data-requests")
    @Operation(summary = "Ask about my data {type: ACCESS|CORRECTION|DELETION|OBJECTION|MARKETING_OPT_OUT, details}")
    public ResponseEntity<ApiResponse<AccountRequests.AccountRequestView>> request(
            @RequestBody(required = false) AccountRequests.@Nullable NewAccountRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Request received", HttpStatus.CREATED, requests.create(request)));
    }

    @DeleteMapping
    @Operation(summary = "Erase my account (a sign-in within the last 10 minutes; an owner hands ownership over first)")
    public ResponseEntity<ApiResponse<Void>> erase() {
        erasure.eraseMine();
        return ResponseEntity.ok(ApiResponse.success("Your account is erased", HttpStatus.OK, null));
    }
}
