package com.pointregister.rental.api;

import com.pointregister.booking.domain.Booking;
import com.pointregister.rental.application.RentalService;
import com.pointregister.rental.domain.RentalCharge;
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

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The Rental and Events pack's own features on the bookings block: returns due and their inspections
 * (RETURN_INSPECTION), charges to the hirer and the deposit's settlement (DAMAGE_CHARGES), and how much each rental
 * asset was out (UTILISATION). Booking, checking out and cancelling stay under {@code /bookings}. Each answers 404
 * FEATURE_NOT_ENABLED to an organisation whose sectors do not include it.
 */
@RestController
@NullMarked
@Tag(name = "Rental")
public class RentalController {
    private final RentalService rental;

    public RentalController(RentalService rental) {
        this.rental = rental;
    }

    @GetMapping("/rental/bookings")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Rental bookings to pick (?q= number, hirer or phone; ?status=, default CHECKED_OUT and RETURNED; ?branchId=), newest first, at most 50")
    public ResponseEntity<ApiResponse<List<RentalService.BookingPick>>> bookings(@RequestParam(required = false) @Nullable String q,
                                                                               @RequestParam(required = false) Booking.@Nullable Status status,
                                                                               @RequestParam(required = false) @Nullable UUID branchId) {
        return ResponseEntity.ok(ApiResponse.success("Bookings retrieved successfully", HttpStatus.OK, rental.bookings(q, status, branchId)));
    }

    @GetMapping("/rental/bookings/{bookingId}/items")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A rental booking's assets for the return form: lot size (quantity), replacement cost a piece, rate a day, returned; 404 for a booking with no rental asset")
    public ResponseEntity<ApiResponse<RentalService.RentalItems>> items(@PathVariable UUID bookingId) {
        return ResponseEntity.ok(ApiResponse.success("Items retrieved successfully", HttpStatus.OK, rental.items(bookingId)));
    }

    @GetMapping("/rental/returns/due")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Checked-out rental bookings (?branchId=), the earliest due first: counts overdue, due today and due within 7 days")
    public ResponseEntity<ApiResponse<RentalService.ReturnsDue>> returnsDue(@RequestParam(required = false) @Nullable UUID branchId) {
        RentalService.ReturnsDue due = rental.returnsDue(branchId);
        return listed(due.truncated()).body(ApiResponse.success("Returns due retrieved successfully", HttpStatus.OK, due));
    }

    @PostMapping("/rental/bookings/{bookingId}/returns")
    @PreAuthorize("@access.can('BOOKING_MANAGE')")
    @Operation(summary = "A return inspection {version (the booking's), returnedAt?, lines: [{assetId, returned?, damaged?, missing?, "
            + "condition? GOOD|FAIR|POOR|BROKEN, damagedEach?, missingEach?, note?}], inspectionTemplateId?, chargeLate? (default true), note?}: "
            + "charges damaged and missing pieces and a late return, takes missing pieces off a lot's quantity, gives the assets back")
    public ResponseEntity<ApiResponse<RentalService.ReturnView>> recordReturn(@PathVariable UUID bookingId, @RequestBody RentalService.ReturnIn request) {
        return new ResponseEntity<>(ApiResponse.success("Return recorded", HttpStatus.CREATED, rental.recordReturn(bookingId, request)), HttpStatus.CREATED);
    }

    @GetMapping("/rental/returns")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Return inspections (?bookingId=&branchId=&from=&to=, default the last 90 days), newest first")
    public ResponseEntity<ApiResponse<RentalService.Returns>> returns(
            @RequestParam(required = false) @Nullable UUID bookingId, @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to) {
        RentalService.Returns returns = rental.returns(bookingId, branchId, from, to);
        return listed(returns.truncated()).body(ApiResponse.success("Returns retrieved successfully", HttpStatus.OK, returns));
    }

    @GetMapping("/rental/returns/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A return inspection with its lines and charges")
    public ResponseEntity<ApiResponse<RentalService.ReturnView>> returnInspection(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Return retrieved successfully", HttpStatus.OK, rental.returnInspection(id)));
    }

    @GetMapping("/rental/charges")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Charges to hirers (?status=OPEN|INVOICED|DEDUCTED|PAID|WAIVED&kind=DAMAGED|MISSING|LATE_RETURN|CLEANING|OTHER"
            + "&bookingId=&branchId=&from=&to=&number=), newest first; totals by status and kind of every status and kind")
    public ResponseEntity<ApiResponse<RentalService.Charges>> charges(
            @RequestParam(required = false) RentalCharge.@Nullable Status status, @RequestParam(required = false) RentalCharge.@Nullable Kind kind,
            @RequestParam(required = false) @Nullable UUID bookingId, @RequestParam(required = false) @Nullable UUID branchId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to,
            @RequestParam(required = false) @Nullable String number) {
        RentalService.Charges charges = rental.charges(status, kind, bookingId, branchId, from, to, number);
        return listed(charges.truncated()).body(ApiResponse.success("Charges retrieved successfully", HttpStatus.OK, charges));
    }

    @GetMapping("/rental/charges/{id}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A charge")
    public ResponseEntity<ApiResponse<RentalService.ChargeView>> charge(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Charge retrieved successfully", HttpStatus.OK, rental.charge(id)));
    }

    @PostMapping("/rental/charges")
    @PreAuthorize("@access.can('BOOKING_MANAGE')")
    @Operation(summary = "A charge by hand {bookingId, assetId?, kind, quantity? (default 1), unitAmount, description, note?} on a checked-out or returned booking")
    public ResponseEntity<ApiResponse<RentalService.ChargeView>> createCharge(@RequestBody RentalService.ChargeIn request) {
        return new ResponseEntity<>(ApiResponse.success("Charge raised", HttpStatus.CREATED, rental.createCharge(request)), HttpStatus.CREATED);
    }

    @PatchMapping("/rental/charges/{id}")
    @PreAuthorize("@access.can('BOOKING_MANAGE')")
    @Operation(summary = "A charge's status {version, status? INVOICED (invoicedOn?)|DEDUCTED|PAID (settledOn?, receiptReference?)|WAIVED (reason), "
            + "unitAmount?, quantity? (while open), receiptReference?, note?}; \"\" empties a text")
    public ResponseEntity<ApiResponse<RentalService.ChargeView>> updateCharge(@PathVariable UUID id, @RequestBody RentalService.ChargeChange request) {
        return ResponseEntity.ok(ApiResponse.success("Charge saved", HttpStatus.OK, rental.updateCharge(id, request)));
    }

    @GetMapping("/rental/bookings/{bookingId}/settlement")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "A rental booking's charges against its deposit: charged, deducted, paid, owed, waived, deposit left")
    public ResponseEntity<ApiResponse<RentalService.Settlement>> settlement(@PathVariable UUID bookingId) {
        return ResponseEntity.ok(ApiResponse.success("Settlement retrieved successfully", HttpStatus.OK, rental.settlement(bookingId)));
    }

    @GetMapping("/rental/utilisation")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "Rental assets' utilisation (?branchId=&categoryId=&from=&to=, default the last 90 days, at most 366): days out, bookings, "
            + "revenue, idle; by category and month")
    public ResponseEntity<ApiResponse<RentalService.Utilisation>> utilisation(
            @RequestParam(required = false) @Nullable UUID branchId, @RequestParam(required = false) @Nullable UUID categoryId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) @Nullable LocalDate to) {
        RentalService.Utilisation u = rental.utilisation(branchId, categoryId, from, to);
        return listed(u.truncated()).body(ApiResponse.success("Utilisation retrieved successfully", HttpStatus.OK, u));
    }

    /** {@code X-Result-Truncated: true} when a list stopped at its 5,000 rows. */
    private static ResponseEntity.BodyBuilder listed(boolean truncated) {
        ResponseEntity.BodyBuilder ok = ResponseEntity.ok();
        if (truncated) ok.header("X-Result-Truncated", "true");
        return ok;
    }
}
