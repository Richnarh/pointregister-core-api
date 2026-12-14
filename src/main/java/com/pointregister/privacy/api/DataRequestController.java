package com.pointregister.privacy.api;

import com.pointregister.privacy.application.DataRequests;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * Requests about personal data the organisation holds (Act 843: access, correction, deletion, objection), each with its
 * 40-day clock (21 for an objection). Owners and Admins ({@code DATA_REQUEST_MANAGE}).
 */
@RestController
@NullMarked
@Tag(name = "Data requests")
@RequestMapping("/data-requests")
@PreAuthorize("@access.can('DATA_REQUEST_MANAGE')")
public class DataRequestController {
    private final DataRequests requests;

    public DataRequestController(DataRequests requests) {
        this.requests = requests;
    }

    @GetMapping
    @Operation(summary = "Requests: status open (default, by due date), closed or all")
    public ResponseEntity<ApiResponse<PagedResult<DataRequests.DataRequestView>>> list(
            @RequestParam(required = false) @Nullable String status, Pageable pageable) {
        return ResponseEntity.ok(ApiResponse.success("Requests retrieved", HttpStatus.OK, requests.list(pageable, status)));
    }

    @PostMapping
    @Operation(summary = "Log a request {requesterName, requesterContact, requesterMembershipId?, type, details, receivedAt?, source?}")
    public ResponseEntity<ApiResponse<DataRequests.DataRequestView>> create(
            @RequestBody(required = false) DataRequests.@Nullable NewDataRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Request logged", HttpStatus.CREATED, requests.create(request)));
    }

    @GetMapping("/{id}")
    @Operation(summary = "One request")
    public ResponseEntity<ApiResponse<DataRequests.DataRequestView>> get(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Request retrieved", HttpStatus.OK, requests.get(id)));
    }

    @PatchMapping("/{id}")
    @Operation(summary = "Move a request on {status?, assignedMembershipId?, clearAssignee?, outcome?, details?, version}")
    public ResponseEntity<ApiResponse<DataRequests.DataRequestView>> update(@PathVariable UUID id,
            @RequestBody(required = false) DataRequests.@Nullable DataRequestPatch request) {
        return ResponseEntity.ok(ApiResponse.success("Request saved", HttpStatus.OK, requests.update(id, request)));
    }
}
