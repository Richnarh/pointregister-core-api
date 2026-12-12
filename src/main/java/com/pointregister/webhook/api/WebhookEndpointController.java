package com.pointregister.webhook.api;

import com.pointregister.factory.Pagination;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.ApiResponse;
import com.pointregister.webhook.application.WebhookEndpointService;
import com.pointregister.webhook.domain.WebhookDelivery;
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
 * Outgoing webhooks: the organisation's endpoints and their deliveries (WEBHOOK_MANAGE: Owner and Admin). The paths
 * are {@code /webhook-endpoints}, since {@code /webhooks/...} takes the providers' incoming callbacks.
 */
@RestController
@NullMarked
@Tag(name = "Webhooks")
public class WebhookEndpointController {
    static final int MAX_PAGE_SIZE = 100;

    private final WebhookEndpointService webhooks;
    private final com.pointregister.access.application.AccessService access;

    public WebhookEndpointController(WebhookEndpointService webhooks, com.pointregister.access.application.AccessService access) {
        this.webhooks = webhooks;
        this.access = access;
    }

    @GetMapping("/developer/webhook-events")
    @Operation(summary = "Every webhook event with its description and a sample body (the developer docs). Any API key, or a member "
            + "with API_KEY_MANAGE or WEBHOOK_MANAGE; anyone else 404 NOT_FOUND")
    public ResponseEntity<ApiResponse<List<WebhookEndpointService.EventType>>> developerEvents() {
        com.pointregister.apikey.api.DeveloperDocsController.requireReader(access);
        return ResponseEntity.ok(ApiResponse.success("Webhook events retrieved successfully", HttpStatus.OK, WebhookEndpointService.catalogue()));
    }

    public record VersionRequest(@Nullable Long version) {
    }

    @GetMapping("/webhook-endpoints")
    @PreAuthorize("@access.can('WEBHOOK_MANAGE')")
    @Operation(summary = "The webhook endpoints, newest first, with their deliveries waiting and failed (last 7 days)")
    public ResponseEntity<ApiResponse<List<WebhookEndpointService.EndpointView>>> list() {
        return ResponseEntity.ok(ApiResponse.success("Webhook endpoints retrieved successfully", HttpStatus.OK, webhooks.list()));
    }

    @GetMapping("/webhook-endpoints/events")
    @PreAuthorize("@access.can('WEBHOOK_MANAGE')")
    @Operation(summary = "The events an endpoint can ask for, each with a plain description and a sample body")
    public ResponseEntity<ApiResponse<List<WebhookEndpointService.EventType>>> events() {
        return ResponseEntity.ok(ApiResponse.success("Webhook events retrieved successfully", HttpStatus.OK, webhooks.events()));
    }

    @PostMapping("/webhook-endpoints")
    @PreAuthorize("@access.can('WEBHOOK_MANAGE')")
    @Operation(summary = "Add an endpoint {url (https), description?, events, branchIds?, sectorCodes?, maxConcurrency? (1-10, 4), "
            + "includeImportedAssets? (false)}; answers the signing secret once. 400 URL_INVALID, EVENTS_INVALID, TOO_MANY_ENDPOINTS, "
            + "MAX_CONCURRENCY_INVALID; 402 PLAN_LIMIT; 404 BRANCH_NOT_FOUND, SECTOR_NOT_FOUND")
    public ResponseEntity<ApiResponse<WebhookEndpointService.WithSecret>> create(@RequestBody WebhookEndpointService.EndpointRequest request) {
        return new ResponseEntity<>(ApiResponse.success("Webhook endpoint created", HttpStatus.CREATED, webhooks.create(request)),
                HttpStatus.CREATED);
    }

    @GetMapping("/webhook-endpoints/{id}")
    @PreAuthorize("@access.can('WEBHOOK_MANAGE')")
    @Operation(summary = "An endpoint. 404 ENDPOINT_NOT_FOUND")
    public ResponseEntity<ApiResponse<WebhookEndpointService.EndpointView>> get(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Webhook endpoint retrieved successfully", HttpStatus.OK, webhooks.get(id)));
    }

    @PatchMapping("/webhook-endpoints/{id}")
    @PreAuthorize("@access.can('WEBHOOK_MANAGE')")
    @Operation(summary = "Change an endpoint {version, url?, description?, events?, branchIds?, sectorCodes?, maxConcurrency?, "
            + "includeImportedAssets?}. 400 MAX_CONCURRENCY_INVALID; 409 VERSION_CONFLICT")
    public ResponseEntity<ApiResponse<WebhookEndpointService.EndpointView>> update(@PathVariable UUID id,
                                                                                   @RequestBody WebhookEndpointService.EndpointRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Webhook endpoint updated", HttpStatus.OK, webhooks.update(id, request)));
    }

    @DeleteMapping("/webhook-endpoints/{id}")
    @PreAuthorize("@access.can('WEBHOOK_MANAGE')")
    @Operation(summary = "Remove an endpoint (?version=); its deliveries still waiting end FAILED")
    public ResponseEntity<ApiResponse<Void>> delete(@PathVariable UUID id, @RequestParam(required = false) @Nullable Long version) {
        webhooks.delete(id, version);
        return ResponseEntity.ok(ApiResponse.success("Webhook endpoint removed", HttpStatus.OK, null));
    }

    @PostMapping("/webhook-endpoints/{id}/enable")
    @PreAuthorize("@access.can('WEBHOOK_MANAGE')")
    @Operation(summary = "Turn an endpoint back on {version}: what waits is sent again")
    public ResponseEntity<ApiResponse<WebhookEndpointService.EndpointView>> enable(@PathVariable UUID id, @RequestBody VersionRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Webhook endpoint turned on", HttpStatus.OK, webhooks.enable(id, request.version())));
    }

    @PostMapping("/webhook-endpoints/{id}/disable")
    @PreAuthorize("@access.can('WEBHOOK_MANAGE')")
    @Operation(summary = "Turn an endpoint off {version}: deliveries wait until it is on again")
    public ResponseEntity<ApiResponse<WebhookEndpointService.EndpointView>> disable(@PathVariable UUID id, @RequestBody VersionRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Webhook endpoint turned off", HttpStatus.OK, webhooks.disable(id, request.version())));
    }

    @PostMapping("/webhook-endpoints/{id}/rotate-secret")
    @PreAuthorize("@access.can('WEBHOOK_MANAGE')")
    @Operation(summary = "A new signing secret {version}, answered once; the old one also signs for 24 hours")
    public ResponseEntity<ApiResponse<WebhookEndpointService.WithSecret>> rotate(@PathVariable UUID id, @RequestBody VersionRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Signing secret rotated", HttpStatus.OK, webhooks.rotateSecret(id, request.version())));
    }

    @PostMapping("/webhook-endpoints/{id}/test")
    @PreAuthorize("@access.can('WEBHOOK_MANAGE')")
    @Operation(summary = "Send a webhook.test event within seconds; follow it with GET /webhook-deliveries/{id}")
    public ResponseEntity<ApiResponse<WebhookEndpointService.DeliveryView>> test(@PathVariable UUID id) {
        return new ResponseEntity<>(ApiResponse.success("Test event queued", HttpStatus.CREATED, webhooks.test(id)), HttpStatus.CREATED);
    }

    @PostMapping("/webhook-endpoints/{id}/redeliver-failed")
    @PreAuthorize("@access.can('WEBHOOK_MANAGE')")
    @Operation(summary = "Send again every FAILED delivery created since a time {since (ISO, 30 days back at most), eventTypes?, dryRun?}: "
            + "each a new delivery with the same event id (10,000 at most); answers {matching, queued}. "
            + "400 SINCE_REQUIRED, SINCE_INVALID, EVENTS_INVALID")
    public ResponseEntity<ApiResponse<WebhookEndpointService.BulkResend>> redeliverFailed(
            @PathVariable UUID id, @RequestBody(required = false) WebhookEndpointService.@Nullable RedeliverFailed request) {
        return ResponseEntity.ok(ApiResponse.success("Failed deliveries queued again", HttpStatus.OK, webhooks.redeliverFailed(id, request)));
    }

    @GetMapping("/webhook-endpoints/{id}/deliveries")
    @PreAuthorize("@access.can('WEBHOOK_MANAGE')")
    @Operation(summary = "The endpoint's deliveries, newest first (?status=PENDING|SUCCEEDED|FAILED&event=&from=&to=&page=&size=)")
    public ResponseEntity<ApiResponse<PagedResult<WebhookEndpointService.DeliveryView>>> deliveries(
            @PathVariable UUID id, @RequestParam(required = false) WebhookDelivery.@Nullable Status status,
            @RequestParam(required = false) @Nullable String event,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to,
            @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(ApiResponse.success("Webhook deliveries retrieved successfully", HttpStatus.OK,
                webhooks.deliveries(id, Pagination.pageRequest(page, size, MAX_PAGE_SIZE), status, event, from, to)));
    }

    @GetMapping("/webhook-deliveries/{id}")
    @PreAuthorize("@access.can('WEBHOOK_MANAGE')")
    @Operation(summary = "A delivery with its body and its tries (status, time, the first 2 KB of each answer). 404 DELIVERY_NOT_FOUND")
    public ResponseEntity<ApiResponse<WebhookEndpointService.DeliveryDetail>> delivery(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Webhook delivery retrieved successfully", HttpStatus.OK, webhooks.delivery(id)));
    }

    @PostMapping("/webhook-deliveries/{id}/redeliver")
    @PreAuthorize("@access.can('WEBHOOK_MANAGE')")
    @Operation(summary = "Send a delivery again, from the start of the retry schedule. 409 ENDPOINT_REMOVED")
    public ResponseEntity<ApiResponse<WebhookEndpointService.DeliveryView>> redeliver(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Delivery queued again", HttpStatus.OK, webhooks.redeliver(id)));
    }
}
