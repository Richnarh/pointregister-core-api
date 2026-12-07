package com.pointregister.religious.api;

import com.pointregister.religious.application.ReligiousService;
import com.pointregister.religious.domain.Resolution;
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

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The Religious Organisations pack: the faith tree (FAITH_TREE), donations and letters (DONATIONS), hire of chairs and
 * canopies (RENTALS), clergy postings (CLERGY_POSTINGS) and trustee resolutions (TRUSTEE_APPROVALS). Each answers 404
 * FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@RestController
@NullMarked
@Tag(name = "Religious")
public class ReligiousController {
    private final ReligiousService rel;

    public ReligiousController(ReligiousService rel) {
        this.rel = rel;
    }

    // ---- the faith tree

    @GetMapping("/religious/tree")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The faith body's tree in reach: each branch with its level, assets, value, donated items and children")
    public ResponseEntity<ApiResponse<List<ReligiousService.TreeNode>>> tree() {
        return ResponseEntity.ok(ApiResponse.success("Tree retrieved successfully", HttpStatus.OK, rel.tree()));
    }

    @PostMapping("/religious/tree/nodes")
    @PreAuthorize("@access.can('BRANCH_MANAGE')")
    @Operation(summary = "A level of the tree at once {parentId, level (Area, District, Local assembly ...), names[]} (at most 100)")
    public ResponseEntity<ApiResponse<List<ReligiousService.TreeNode>>> addNodes(@RequestBody ReligiousService.NodesIn request) {
        return new ResponseEntity<>(ApiResponse.success("Branches added", HttpStatus.CREATED, rel.addNodes(request)), HttpStatus.CREATED);
    }

    @PutMapping("/religious/tree/{branchId}/level")
    @PreAuthorize("@access.can('BRANCH_MANAGE')")
    @Operation(summary = "A branch's level {level}")
    public ResponseEntity<ApiResponse<List<ReligiousService.TreeNode>>> setLevel(@PathVariable UUID branchId, @RequestBody ReligiousService.LevelIn request) {
        return ResponseEntity.ok(ApiResponse.success("Level saved", HttpStatus.OK, rel.setLevel(branchId, request)));
    }

    // ---- donations

    @GetMapping("/religious/donations")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The donation register (?donor=&from=&to=&branchId=): donated items, and each donor's items, value and letters")
    public ResponseEntity<ApiResponse<ReligiousService.Donations>> donations(@RequestParam(required = false) @Nullable String donor,
                                                                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
                                                                            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to,
                                                                            @RequestParam(required = false) @Nullable UUID branchId) {
        return ResponseEntity.ok(ApiResponse.success("Donations retrieved successfully", HttpStatus.OK, rel.donations(donor, from, to, branchId)));
    }

    @GetMapping("/religious/donations/letters")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Letters of appreciation (?donor=&branchId=), latest first; only those whose items are all in reach")
    public ResponseEntity<ApiResponse<List<ReligiousService.LetterView>>> letters(@RequestParam(required = false) @Nullable String donor,
                                                                                @RequestParam(required = false) @Nullable UUID branchId) {
        return ResponseEntity.ok(ApiResponse.success("Letters retrieved successfully", HttpStatus.OK, rel.letters(donor, branchId)));
    }

    @PostMapping("/religious/donations/letters")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "A letter of appreciation {donor, assetIds? (default: their items not yet thanked), signedBy?, message?, issuedOn?}")
    public ResponseEntity<ApiResponse<ReligiousService.LetterView>> issueLetter(@RequestBody ReligiousService.LetterIn request) {
        return new ResponseEntity<>(ApiResponse.success("Letter issued", HttpStatus.CREATED, rel.issueLetter(request)), HttpStatus.CREATED);
    }

    @GetMapping(value = "/religious/donations/letters/{id}/pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The letter of appreciation (PDF; ?disposition=inline)")
    public ResponseEntity<byte[]> letterPdf(@PathVariable UUID id, @RequestParam(required = false) @Nullable String disposition) {
        return file(rel.letterPdf(id), disposition);
    }

    // ---- rentals

    @PostMapping("/religious/rentals/quote")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "What a hire costs {items: [{assetId, quantity?}], from, to}: day rate x quantity x days; use the total as the booking's rentalAmount")
    public ResponseEntity<ApiResponse<ReligiousService.Quote>> quote(@RequestBody ReligiousService.QuoteIn request) {
        return ResponseEntity.ok(ApiResponse.success("Quote", HttpStatus.OK, rel.quote(request)));
    }

    @GetMapping("/religious/rentals")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The hires (?from=&to=&status=&branchId=): due, paid and balance of each, the totals and what came in each month")
    public ResponseEntity<ApiResponse<ReligiousService.Rentals>> rentals(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
                                                                        @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to,
                                                                        @RequestParam(required = false) @Nullable String status,
                                                                        @RequestParam(required = false) @Nullable UUID branchId) {
        return ResponseEntity.ok(ApiResponse.success("Rentals retrieved successfully", HttpStatus.OK, rel.rentals(from, to, status, branchId)));
    }

    @GetMapping("/religious/rentals/{bookingId}/payments")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A hire's payments")
    public ResponseEntity<ApiResponse<List<ReligiousService.PaymentView>>> payments(@PathVariable UUID bookingId) {
        return ResponseEntity.ok(ApiResponse.success("Payments retrieved successfully", HttpStatus.OK, rel.payments(bookingId)));
    }

    @PostMapping("/religious/rentals/{bookingId}/payments")
    @PreAuthorize("@access.can('BOOKING_MANAGE')")
    @Operation(summary = "A payment for a hire {amount, method CASH|MOBILE_MONEY|BANK|CHEQUE, paidOn?, payer?, reference?}: receipted RCT-yyyy-nnnnn")
    public ResponseEntity<ApiResponse<ReligiousService.PaymentView>> pay(@PathVariable UUID bookingId, @RequestBody ReligiousService.PaymentIn request) {
        return new ResponseEntity<>(ApiResponse.success("Payment recorded", HttpStatus.CREATED, rel.pay(bookingId, request)), HttpStatus.CREATED);
    }

    @GetMapping(value = "/religious/rentals/payments/{id}/receipt", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A payment's receipt (PDF; ?disposition=inline)")
    public ResponseEntity<byte[]> receipt(@PathVariable UUID id, @RequestParam(required = false) @Nullable String disposition) {
        return file(rel.receipt(id), disposition);
    }

    // ---- clergy postings

    @GetMapping("/religious/postings/holdings")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "What a minister holds at an assembly and those below it (?membershipId=&branchId=): the items a posting hands over by default")
    public ResponseEntity<ApiResponse<List<ReligiousService.HandedOver>>> holdings(@RequestParam(required = false) @Nullable UUID membershipId,
                                                                                 @RequestParam(required = false) @Nullable UUID branchId) {
        return ResponseEntity.ok(ApiResponse.success("Holdings retrieved successfully", HttpStatus.OK, rel.holdings(membershipId, branchId)));
    }

    @GetMapping("/religious/postings")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Clergy postings in reach (?branchId=), latest first, with the items handed over")
    public ResponseEntity<ApiResponse<List<ReligiousService.PostingView>>> postings(@RequestParam(required = false) @Nullable UUID branchId) {
        return ResponseEntity.ok(ApiResponse.success("Postings retrieved successfully", HttpStatus.OK, rel.postings(branchId)));
    }

    @PostMapping("/religious/postings")
    @PreAuthorize("@access.can('CUSTODY_MANAGE')")
    @Operation(summary = "A minister posted {outgoingMembershipId, incomingMembershipId, branchId, toBranchId?, effectiveOn?, note?, assetIds? (default: "
            + "all in the outgoing minister's care at the assembly)}: the items handed over to the successor")
    public ResponseEntity<ApiResponse<ReligiousService.PostingView>> post(@RequestBody ReligiousService.PostingIn request) {
        return new ResponseEntity<>(ApiResponse.success("Posting recorded", HttpStatus.CREATED, rel.post(request)), HttpStatus.CREATED);
    }

    @GetMapping(value = "/religious/postings/{id}/handover", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The handover note (PDF) for both ministers and a witness to sign")
    public ResponseEntity<byte[]> handover(@PathVariable UUID id, @RequestParam(required = false) @Nullable String disposition) {
        return file(rel.handover(id), disposition);
    }

    // ---- trustees

    @GetMapping("/religious/trustees")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The trustees serving")
    public ResponseEntity<ApiResponse<List<ReligiousService.TrusteeView>>> trustees() {
        return ResponseEntity.ok(ApiResponse.success("Trustees retrieved successfully", HttpStatus.OK, rel.trustees()));
    }

    @PostMapping("/religious/trustees")
    @PreAuthorize("@access.can('ORG_MANAGE')")
    @Operation(summary = "Appoint a trustee {membershipId, appointedOn?}")
    public ResponseEntity<ApiResponse<List<ReligiousService.TrusteeView>>> appoint(@RequestBody ReligiousService.TrusteeIn request) {
        return new ResponseEntity<>(ApiResponse.success("Trustee appointed", HttpStatus.CREATED, rel.appoint(request)), HttpStatus.CREATED);
    }

    @DeleteMapping("/religious/trustees/{id}")
    @PreAuthorize("@access.can('ORG_MANAGE')")
    @Operation(summary = "A trustee stands down")
    public ResponseEntity<ApiResponse<List<ReligiousService.TrusteeView>>> standDown(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Trustee stood down", HttpStatus.OK, rel.standDown(id)));
    }

    @GetMapping("/religious/resolutions")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Resolutions put to the trustees (?status=PENDING|APPROVED|REJECTED|WITHDRAWN), latest first, with the votes")
    public ResponseEntity<ApiResponse<List<ReligiousService.ResolutionView>>> resolutions(@RequestParam(required = false) Resolution.@Nullable Status status) {
        return ResponseEntity.ok(ApiResponse.success("Resolutions retrieved successfully", HttpStatus.OK, rel.resolutions(status)));
    }

    @PostMapping("/religious/resolutions")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Put a resolution to the trustees {action DISPOSE|TRANSFER|LEASE|MORTGAGE, assetIds (property vested in them), reason}")
    public ResponseEntity<ApiResponse<ReligiousService.ResolutionView>> propose(@RequestBody ReligiousService.ResolutionIn request) {
        return new ResponseEntity<>(ApiResponse.success("Resolution put", HttpStatus.CREATED, rel.propose(request)), HttpStatus.CREATED);
    }

    @PostMapping("/religious/resolutions/{id}/vote")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A trustee's vote {version, approve, note?}: carried by a simple majority of the trustees serving")
    public ResponseEntity<ApiResponse<ReligiousService.ResolutionView>> vote(@PathVariable UUID id, @RequestBody ReligiousService.VoteIn request) {
        return ResponseEntity.ok(ApiResponse.success("Vote recorded", HttpStatus.OK, rel.vote(id, request)));
    }

    @PostMapping("/religious/resolutions/{id}/withdraw")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Withdraw a pending resolution {version}")
    public ResponseEntity<ApiResponse<ReligiousService.ResolutionView>> withdraw(@PathVariable UUID id, @RequestBody ReligiousService.VoteIn request) {
        return ResponseEntity.ok(ApiResponse.success("Resolution withdrawn", HttpStatus.OK, rel.withdraw(id, request)));
    }

    private static ResponseEntity<byte[]> file(ReligiousService.Document d, @Nullable String disposition) {
        ContentDisposition cd = ("inline".equalsIgnoreCase(disposition) ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(d.fileName(), StandardCharsets.UTF_8).build();
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, cd.toString()).contentType(MediaType.parseMediaType(d.contentType()))
                .body(d.bytes());
    }
}
