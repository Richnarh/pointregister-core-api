package com.pointregister.access.api;

import com.pointregister.access.api.AccessRecords.*;
import com.pointregister.access.application.MemberService;
import com.pointregister.access.domain.Membership;
import com.pointregister.factory.Pagination;
import com.pointregister.records.PagedResult;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@NullMarked
@Tag(name = "Members")
public class MemberController {
    private static final int MAX_PAGE_SIZE = 100;

    private final MemberService memberService;

    public MemberController(MemberService memberService) {
        this.memberService = memberService;
    }

    @GetMapping("/members")
    @PreAuthorize("@access.can('USER_MANAGE')")
    @Operation(summary = "Members with role, home branch and branch scope (?q=&status=&role=&needsHomeBranch=true)")
    public ResponseEntity<ApiResponse<PagedResult<MemberView>>> list(@RequestParam(defaultValue = "0") int page,
                                                                     @RequestParam(defaultValue = "25") int size,
                                                                     @RequestParam(required = false) @Nullable String q,
                                                                     @RequestParam(required = false) Membership.@Nullable Status status,
                                                                     @RequestParam(required = false) @Nullable String role,
                                                                     @RequestParam(defaultValue = "false") boolean needsHomeBranch) {
        return ResponseEntity.ok(ApiResponse.success("Members retrieved successfully", HttpStatus.OK,
                memberService.list(Pagination.pageRequest(page, size, MAX_PAGE_SIZE), q, status, role, needsHomeBranch)));
    }

    @GetMapping("/members/pick")
    @PreAuthorize("@access.can('USER_MANAGE') or @access.can('CUSTODY_MANAGE') or @access.can('ORG_MANAGE') or @access.can('INSPECTION_PERFORM') or @access.can('CLEARANCE_MANAGE')")
    @Operation(summary = "Active members to pick (?q= name or email), at most 50: {membershipId, name, email, homeBranchId, homeBranchName}")
    public ResponseEntity<ApiResponse<java.util.List<MemberService.MemberPick>>> pick(@RequestParam(required = false) @Nullable String q) {
        return ResponseEntity.ok(ApiResponse.success("Members retrieved successfully", HttpStatus.OK, memberService.pick(q)));
    }

    @GetMapping("/members/{id}")
    @PreAuthorize("@access.can('USER_MANAGE')")
    @Operation(summary = "Fetch a member")
    public ResponseEntity<ApiResponse<MemberView>> get(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Member retrieved successfully", HttpStatus.OK, memberService.get(id)));
    }

    @PatchMapping("/members/{id}")
    @PreAuthorize("@access.can('USER_MANAGE')")
    @Operation(summary = "Change a member's role, status, home branch or branch scope (send the version read)")
    public ResponseEntity<ApiResponse<MemberView>> update(@PathVariable UUID id, @Valid @RequestBody UpdateMemberRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Member updated successfully", HttpStatus.OK, memberService.update(id, request)));
    }

    @DeleteMapping("/members/{id}")
    @PreAuthorize("@access.can('USER_MANAGE')")
    @Operation(summary = "Remove a member from the organisation")
    public ResponseEntity<ApiResponse<Void>> remove(@PathVariable UUID id) {
        memberService.remove(id);
        return ResponseEntity.ok(ApiResponse.success("Member removed", HttpStatus.OK, null));
    }

    @PostMapping("/organisation/transfer-ownership")
    @PreAuthorize("@access.can('OWNERSHIP_TRANSFER')")
    @Operation(summary = "Hand ownership to another member (needs a sign-in in the last 10 minutes)")
    public ResponseEntity<ApiResponse<MemberView>> transferOwnership(@Valid @RequestBody TransferOwnershipRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Ownership transferred. Your role is now Admin.", HttpStatus.OK,
                memberService.transferOwnership(request.membershipId())));
    }
}
