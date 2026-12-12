package com.pointregister.apikey.api;

import com.pointregister.apikey.application.DeveloperShareLinks;
import com.pointregister.identity.application.RateLimiter;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * Share links to the developer docs: managed by those with {@code API_KEY_MANAGE}; the shared view
 * ({@code /developer/shared/{token}}, no sign-in) shows the docs only, never indexed, cached or referred.
 */
@RestController
@NullMarked
@Tag(name = "API keys")
public class DeveloperShareLinkController {
    /** Opens of the shared view from one address, a minute. */
    static final int OPENS_PER_MINUTE = 30;

    private final DeveloperShareLinks links;
    private final DeveloperContract contract;
    private final RateLimiter limiter;

    public DeveloperShareLinkController(DeveloperShareLinks links, DeveloperContract contract, RateLimiter limiter) {
        this.links = links;
        this.contract = contract;
        this.limiter = limiter;
    }

    public record RevokeRequest(@Nullable Long version) {
    }

    @GetMapping("/developer/share-links")
    @PreAuthorize("@access.can('API_KEY_MANAGE')")
    @Operation(summary = "The developer docs' share links, newest first (revoked and expired ones too)")
    public ResponseEntity<ApiResponse<List<DeveloperShareLinks.LinkView>>> list() {
        return ResponseEntity.ok(ApiResponse.success("Share links retrieved", HttpStatus.OK, links.list()));
    }

    @PostMapping("/developer/share-links")
    @PreAuthorize("@access.can('API_KEY_MANAGE')")
    @Operation(summary = "Share the developer docs with someone outside {label, expiresInDays? (1 to 30, default 7)}: the url is shown once")
    public ResponseEntity<ApiResponse<DeveloperShareLinks.CreatedLink>> create(@RequestBody(required = false) DeveloperShareLinks.@Nullable NewLink request) {
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(ApiResponse.success("Share link created", HttpStatus.CREATED, links.create(request)));
    }

    @PostMapping("/developer/share-links/{id}/revoke")
    @PreAuthorize("@access.can('API_KEY_MANAGE')")
    @Operation(summary = "Revoke a share link {version}")
    public ResponseEntity<ApiResponse<DeveloperShareLinks.LinkView>> revoke(@PathVariable UUID id,
                                                                            @RequestBody(required = false) @Nullable RevokeRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Share link revoked", HttpStatus.OK,
                links.revoke(id, request == null ? null : request.version())));
    }

    @GetMapping("/developer/shared/{token}")
    @Operation(summary = "A share link's label and expiry, for its read-only docs (public; 404 unknown, 410 SHARE_LINK_EXPIRED)")
    public ResponseEntity<ApiResponse<DeveloperShareLinks.SharedView>> shared(@PathVariable String token, HttpServletRequest http,
                                                                              HttpServletResponse response) {
        privateView(response);
        limit(token, http);
        return ResponseEntity.ok(ApiResponse.success("Share link retrieved", HttpStatus.OK, links.open(token, http.getRemoteAddr())));
    }

    @GetMapping(value = "/developer/shared/{token}/openapi.json", produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "The integration contract, through a live share link (public; 404 unknown, 410 SHARE_LINK_EXPIRED)")
    public ResponseEntity<byte[]> sharedContract(@PathVariable String token, HttpServletRequest http, HttpServletResponse response)
            throws Exception {
        privateView(response);
        limit(token, http);
        links.requireLiveLink(token);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(contract.get(http));
    }

    /** A token of the wrong shape is 404 at once (no write); a real try counts towards the address's limit (429). */
    private void limit(String token, HttpServletRequest http) {
        if (!com.pointregister.apikey.application.DeveloperShareRules.looksLikeToken(token)) {
            throw new com.pointregister.exception.ApiError(HttpStatus.NOT_FOUND, "Not found", "NOT_FOUND");
        }
        limiter.consume(RateLimiter.bucket("dev-docs-share", http.getRemoteAddr()), OPENS_PER_MINUTE, Duration.ofMinutes(1),
                "Too many requests. Wait a minute and try again.");
    }

    /** Never indexed, cached, or sent on as a referrer. */
    private static void privateView(HttpServletResponse response) {
        response.setHeader("X-Robots-Tag", "noindex, nofollow");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Cache-Control", "no-store");
    }
}
