package com.pointregister.apikey.api;

import com.pointregister.access.domain.Membership;
import com.pointregister.apikey.application.ApiKeyService;
import com.pointregister.apikey.application.ApiScopes;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.Pageable;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@RestController
@NullMarked
@Tag(name = "API keys")
@RequestMapping("/api-keys")
public class ApiKeyController {
    private final ApiKeyService keys;

    public ApiKeyController(ApiKeyService keys) {
        this.keys = keys;
    }

    /** Create and change. On PATCH every field is optional (null keeps it); {@code version} is required there. */
    public record KeyBody(@Nullable String name, @Nullable String description, @Nullable String roleCode, @Nullable UUID homeBranchId,
                          Membership.@Nullable BranchScope branchScope, @Nullable List<UUID> branchIds,
                          Membership.@Nullable SectorScope sectorScope, @Nullable List<String> sectorCodes,
                          @Nullable List<String> scopes, @Nullable Integer rateLimit, @Nullable OffsetDateTime expiresAt,
                          @Nullable List<String> allowedIps, @Nullable Long version) {
        ApiKeyService.KeyRequest toRequest() {
            return new ApiKeyService.KeyRequest(name, description, roleCode, homeBranchId, branchScope, branchIds, sectorScope,
                    sectorCodes, scopes, rateLimit, expiresAt, allowedIps, version);
        }
    }

    public record VersionBody(@Nullable Long version) {
    }

    public record RotateBody(@Nullable Long version, @Nullable Integer graceHours) {
    }

    @GetMapping
    @PreAuthorize("@access.can('API_KEY_MANAGE')")
    @Operation(summary = "API keys, newest first (?status=ACTIVE|REVOKED|EXPIRED&q=&page=&size=): q matches the name or prefix")
    public ResponseEntity<ApiResponse<PagedResult<ApiKeyService.KeyView>>> list(
            @RequestParam(required = false) ApiKeyService.@Nullable ShownStatus status,
            @RequestParam(required = false) @Nullable String q, Pageable pageable) {
        return ResponseEntity.ok(ApiResponse.success("API keys retrieved", HttpStatus.OK, keys.list(pageable, status, q)));
    }

    @GetMapping("/scopes")
    @PreAuthorize("@access.can('API_KEY_MANAGE')")
    @Operation(summary = "The scope areas: each is <area>:read or <area>:write (write includes read; writable=false areas are read only)")
    public ResponseEntity<ApiResponse<List<ApiScopes.Area>>> scopes() {
        return ResponseEntity.ok(ApiResponse.success("Scopes retrieved", HttpStatus.OK, ApiScopes.AREAS));
    }

    @PostMapping
    @PreAuthorize("@access.can('API_KEY_MANAGE')")
    @Operation(summary = "Create an API key (needs a recent sign-in): name, role (never OWNER), branches and sectors as for a member "
            + "(home branch defaults to yours), scopes, rateLimit (1-600 a minute, default 120), expiresAt, allowedIps (CIDR). "
            + "The key is in the answer once and never again")
    public ResponseEntity<ApiResponse<ApiKeyService.CreatedKey>> create(@RequestBody KeyBody body) {
        return new ResponseEntity<>(ApiResponse.success("API key created", HttpStatus.CREATED, keys.create(body.toRequest())),
                HttpStatus.CREATED);
    }

    @GetMapping("/{id}")
    @PreAuthorize("@access.can('API_KEY_MANAGE')")
    @Operation(summary = "One API key (never the key itself)")
    public ResponseEntity<ApiResponse<ApiKeyService.KeyView>> get(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("API key retrieved", HttpStatus.OK, keys.get(id)));
    }

    @PatchMapping("/{id}")
    @PreAuthorize("@access.can('API_KEY_MANAGE')")
    @Operation(summary = "Change a key's name, description, role, branches, sectors, scopes, rate limit, expiry or allowed IPs "
            + "(sends version; needs a recent sign-in). Applies from the key's next request")
    public ResponseEntity<ApiResponse<ApiKeyService.KeyView>> update(@PathVariable UUID id, @RequestBody KeyBody body) {
        return ResponseEntity.ok(ApiResponse.success("API key updated", HttpStatus.OK, keys.update(id, body.toRequest())));
    }

    @PostMapping("/{id}/clear-expiry")
    @PreAuthorize("@access.can('API_KEY_MANAGE')")
    @Operation(summary = "Remove a key's expiry date (sends version; needs a recent sign-in)")
    public ResponseEntity<ApiResponse<ApiKeyService.KeyView>> clearExpiry(@PathVariable UUID id, @RequestBody(required = false) @Nullable VersionBody body) {
        return ResponseEntity.ok(ApiResponse.success("Expiry removed", HttpStatus.OK, keys.clearExpiry(id, body == null ? null : body.version())));
    }

    @PostMapping("/{id}/rotate")
    @PreAuthorize("@access.can('API_KEY_MANAGE')")
    @Operation(summary = "A new secret for the key, shown once (sends version; graceHours 0-24: how long the old one keeps working; "
            + "needs a recent sign-in)")
    public ResponseEntity<ApiResponse<ApiKeyService.CreatedKey>> rotate(@PathVariable UUID id, @RequestBody(required = false) @Nullable RotateBody body) {
        return ResponseEntity.ok(ApiResponse.success("API key rotated", HttpStatus.OK,
                keys.rotate(id, body == null ? null : body.version(), body == null ? null : body.graceHours())));
    }

    @PostMapping("/{id}/revoke")
    @PreAuthorize("@access.can('API_KEY_MANAGE')")
    @Operation(summary = "Revoke a key at once (sends version; needs a recent sign-in): its next request answers 401 KEY_REVOKED")
    public ResponseEntity<ApiResponse<ApiKeyService.KeyView>> revoke(@PathVariable UUID id, @RequestBody(required = false) @Nullable VersionBody body) {
        return ResponseEntity.ok(ApiResponse.success("API key revoked", HttpStatus.OK, keys.revoke(id, body == null ? null : body.version())));
    }

    @GetMapping("/{id}/requests")
    @PreAuthorize("@access.can('API_KEY_MANAGE')")
    @Operation(summary = "The key's requests, newest first, kept 90 days (?status=2xx|3xx|4xx|5xx&method=&from=&to=&page=&size=; days in UTC)")
    public ResponseEntity<ApiResponse<PagedResult<ApiKeyService.RequestView>>> requests(
            @PathVariable UUID id, @RequestParam(required = false) @Nullable String status,
            @RequestParam(required = false) @Nullable String method,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to,
            Pageable pageable) {
        return ResponseEntity.ok(ApiResponse.success("Requests retrieved", HttpStatus.OK, keys.requests(id, pageable, status, method, from, to)));
    }

    @GetMapping("/{id}/usage")
    @PreAuthorize("@access.can('API_KEY_MANAGE')")
    @Operation(summary = "Requests and errors per day (UTC) for the last ?days= days (1-90, default 30)")
    public ResponseEntity<ApiResponse<ApiKeyService.Usage>> usage(@PathVariable UUID id, @RequestParam(defaultValue = "30") int days) {
        return ResponseEntity.ok(ApiResponse.success("Usage retrieved", HttpStatus.OK, keys.usage(id, days)));
    }
}
