package com.pointregister.land.api;

import com.pointregister.factory.Pagination;
import com.pointregister.land.application.LandRules;
import com.pointregister.land.application.LandService;
import com.pointregister.land.domain.LandDocument;
import com.pointregister.land.domain.LandEncroachment;
import com.pointregister.land.domain.LandPayment;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The Land pack: parcels and their map (LAND_PARCELS), the document vault (DOCUMENT_VAULT), ground rent and rates
 * (LEASES), court hearings (COURT_DATES), patrols and encroachments (ENCROACHMENT). Each answers 404
 * FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@RestController
@NullMarked
@Tag(name = "Land")
public class LandController {
    static final String TRUNCATED = "X-Result-Truncated";

    private final LandService land;

    public LandController(LandService land) {
        this.land = land;
    }

    @GetMapping("/land/parcels")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The parcels (?branchId=&sector=&flag=&q=&page=&size=): tenure, area recorded and measured from the boundary, lease, ground "
            + "rent, rates, litigation, patrols, flags; total acres and how many carry each flag")
    public ResponseEntity<ApiResponse<LandService.Parcels>> parcels(@RequestParam(required = false) @Nullable UUID branchId,
                                                                   @RequestParam(required = false) @Nullable String sector,
                                                                   @RequestParam(required = false) LandRules.@Nullable Flag flag,
                                                                   @RequestParam(required = false) @Nullable String q,
                                                                   @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(ApiResponse.success("Parcels retrieved successfully", HttpStatus.OK,
                land.parcels(branchId, sector, flag, q, Pagination.pageRequest(page, size, 200))));
    }

    @GetMapping("/land/parcels/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A parcel with its boundary points, documents, payments, hearings, patrols and encroachments")
    public ResponseEntity<ApiResponse<LandService.ParcelDetail>> parcel(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Parcel retrieved successfully", HttpStatus.OK, land.parcel(id)));
    }

    @GetMapping("/land/map")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The parcels as GeoJSON (?branchId=&sector=): polygons from their boundaries with code, parcel number, tenure, acres, "
            + "state ENCROACHED|IN_LITIGATION|LEASED|FREE and flags; withoutBoundary counts those left out")
    public ResponseEntity<ApiResponse<ObjectNode>> map(@RequestParam(required = false) @Nullable UUID branchId,
                                                       @RequestParam(required = false) @Nullable String sector) {
        return ResponseEntity.ok(ApiResponse.success("Parcel map retrieved successfully", HttpStatus.OK, land.map(branchId, sector)));
    }

    @GetMapping("/land/documents")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The parcels' documents (?parcelId=&docType=&expiringWithin=days&branchId=); a file: GET /media/{mediaId}/download-url")
    public ResponseEntity<ApiResponse<List<LandService.DocumentView>>> documents(@RequestParam(required = false) @Nullable UUID parcelId,
                                                                                @RequestParam(required = false) LandDocument.@Nullable DocType docType,
                                                                                @RequestParam(required = false) @Nullable Integer expiringWithin,
                                                                                @RequestParam(required = false) @Nullable UUID branchId) {
        return listed("Documents retrieved successfully", land.documents(parcelId, docType, expiringWithin, branchId));
    }

    @PostMapping("/land/documents")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "File a parcel's document {parcelId, docType INDENTURE|LAND_TITLE|SITE_PLAN|SEARCH_REPORT|COURT_ORDER|LEASE_AGREEMENT|"
            + "GROUND_RENT_RECEIPT|RATES_RECEIPT|VALUATION|SURVEY|OTHER, title, mediaId, reference?, issuedOn?, expiresOn?, notes?}")
    public ResponseEntity<ApiResponse<LandService.DocumentView>> fileDocument(@RequestBody LandService.DocumentIn request) {
        return new ResponseEntity<>(ApiResponse.success("Document filed", HttpStatus.CREATED, land.fileDocument(request)), HttpStatus.CREATED);
    }

    @GetMapping("/land/payments")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Ground rent and rates paid (?parcelId=&kind=GROUND_RENT|PROPERTY_RATE&year=&branchId=), newest first")
    public ResponseEntity<ApiResponse<List<LandService.PaymentView>>> payments(@RequestParam(required = false) @Nullable UUID parcelId,
                                                                              @RequestParam(required = false) LandPayment.@Nullable Kind kind,
                                                                              @RequestParam(required = false) @Nullable Integer year,
                                                                              @RequestParam(required = false) @Nullable UUID branchId) {
        return listed("Payments retrieved successfully", land.payments(parcelId, kind, year, branchId));
    }

    @PostMapping("/land/parcels/{id}/payments")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "Ground rent or rates paid {kind, amount, year? (default: the year paid), paidOn?, currency?, paidTo?, reference?}: the "
            + "parcel's due date of that kind moves on a year")
    public ResponseEntity<ApiResponse<LandService.PaymentView>> pay(@PathVariable UUID id, @RequestBody LandService.PaymentIn request) {
        return new ResponseEntity<>(ApiResponse.success("Payment recorded", HttpStatus.CREATED, land.pay(id, request)), HttpStatus.CREATED);
    }

    @GetMapping("/land/hearings")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The court diary (?from= (default today)&to=&parcelId=&branchId=), soonest first")
    public ResponseEntity<ApiResponse<List<LandService.HearingView>>> hearings(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to,
            @RequestParam(required = false) @Nullable UUID parcelId, @RequestParam(required = false) @Nullable UUID branchId) {
        return listed("Hearings retrieved successfully", land.hearings(from, to, parcelId, branchId));
    }

    @PostMapping("/land/parcels/{id}/hearings")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "A hearing {court, hearingOn, suitNumber?, purpose?, lawyer?}: the parcel's next court date and litigation follow")
    public ResponseEntity<ApiResponse<LandService.HearingView>> addHearing(@PathVariable UUID id, @RequestBody LandService.HearingIn request) {
        return new ResponseEntity<>(ApiResponse.success("Hearing added", HttpStatus.CREATED, land.addHearing(id, request)), HttpStatus.CREATED);
    }

    @PatchMapping("/land/hearings/{id}")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "A hearing's outcome {version, status HEARD|ADJOURNED|JUDGMENT|STRUCK_OUT|SETTLED, outcome?, adjournedTo? (adds the next hearing)}")
    public ResponseEntity<ApiResponse<LandService.HearingView>> updateHearing(@PathVariable UUID id, @RequestBody LandService.HearingIn request) {
        return ResponseEntity.ok(ApiResponse.success("Hearing saved", HttpStatus.OK, land.updateHearing(id, request)));
    }

    @PostMapping("/land/parcels/{id}/patrols")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "A patrol {visitedOn?, visitedBy?, pillarsIntact?, signboardStanding?, note?, latitude?, longitude?, mediaIds?, encroachments: "
            + "[{kind STRUCTURE|FARMING|SAND_WINNING|FENCE|DUMPING|OTHER, description, encroacher?}]}: last inspected and the encroachment flag follow")
    public ResponseEntity<ApiResponse<LandService.ParcelDetail>> patrol(@PathVariable UUID id, @RequestBody LandService.PatrolIn request) {
        return new ResponseEntity<>(ApiResponse.success("Patrol recorded", HttpStatus.CREATED, land.patrol(id, request)), HttpStatus.CREATED);
    }

    @GetMapping("/land/encroachments")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Encroachments (?status=OPEN|RESOLVED&parcelId=&branchId=), newest first, with their actions")
    public ResponseEntity<ApiResponse<List<LandService.EncroachmentView>>> encroachments(
            @RequestParam(required = false) LandEncroachment.@Nullable Status status, @RequestParam(required = false) @Nullable UUID parcelId,
            @RequestParam(required = false) @Nullable UUID branchId) {
        return listed("Encroachments retrieved successfully", land.encroachments(status, parcelId, branchId));
    }

    @PostMapping("/land/encroachments/{id}/actions")
    @PreAuthorize("@access.can('ASSET_EDIT')")
    @Operation(summary = "An action on an encroachment {version, action WARNING_LETTER|STOP_WORK_NOTICE|POLICE|COURT|DEMOLITION|NEGOTIATION|OTHER, on?, "
            + "note?, resolve?}")
    public ResponseEntity<ApiResponse<LandService.EncroachmentView>> act(@PathVariable UUID id, @RequestBody LandService.ActionIn request) {
        return ResponseEntity.ok(ApiResponse.success("Action recorded", HttpStatus.OK, land.act(id, request)));
    }

    /** A list, with {@code X-Result-Truncated: true} when it reached {@link LandService#MAX_ROWS} and was cut off. */
    private static <T> ResponseEntity<ApiResponse<List<T>>> listed(String message, List<T> rows) {
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        if (rows.size() >= LandService.MAX_ROWS) ok.header(TRUNCATED, "true");
        return ok.body(ApiResponse.success(message, HttpStatus.OK, rows));
    }
}
