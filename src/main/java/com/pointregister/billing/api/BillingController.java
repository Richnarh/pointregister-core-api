package com.pointregister.billing.api;

import com.pointregister.billing.application.InvoiceService;
import com.pointregister.billing.application.SubscriptionService;
import com.pointregister.billing.domain.Invoice;
import com.pointregister.utils.ApiResponse;
import com.pointregister.utils.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/** The price list (public) and the organisation's subscription, its sector lines, coupon and invoices. */
@RestController
@NullMarked
@Tag(name = "Billing")
public class BillingController {
    private final SubscriptionService subscriptions;
    private final InvoiceService invoices;

    public BillingController(SubscriptionService subscriptions, InvoiceService invoices) {
        this.subscriptions = subscriptions;
        this.invoices = invoices;
    }

    @GetMapping("/prices")
    @Operation(summary = "The price list (public): tiers with their limits, prices by sector, tier and interval, and the multi-sector discount steps")
    public ResponseEntity<ApiResponse<SubscriptionService.PriceList>> prices() {
        return ResponseEntity.ok(ApiResponse.success("Prices retrieved successfully", HttpStatus.OK, subscriptions.prices()));
    }

    @GetMapping("/billing")
    @PreAuthorize("@access.can('BILLING_VIEW')")
    @Operation(summary = "The subscription: interval, cycle, payment method, billing details, coupon, each sector's line with its usage and limits, "
            + "the next invoice and what is overdue")
    public ResponseEntity<ApiResponse<SubscriptionService.BillingView>> billing() {
        return ResponseEntity.ok(ApiResponse.success("Subscription retrieved successfully", HttpStatus.OK, subscriptions.get(CurrentUser.organisationId())));
    }

    @PatchMapping("/billing")
    @PreAuthorize("@access.can('BILLING_MANAGE')")
    @Operation(summary = "Change the interval (monthly to yearly now, yearly to monthly at renewal), payment method (PAYSTACK, BANK_TRANSFER) "
            + "or billing details {version, interval?, paymentMethod?, billingName?, billingAddress?, tin?, billingEmail?}")
    public ResponseEntity<ApiResponse<SubscriptionService.BillingView>> update(@RequestBody SubscriptionService.SubscriptionChange request) {
        return ResponseEntity.ok(ApiResponse.success("Subscription updated", HttpStatus.OK, subscriptions.update(CurrentUser.organisationId(), request)));
    }

    @GetMapping("/billing/quote")
    @PreAuthorize("@access.can('BILLING_VIEW')")
    @Operation(summary = "What moving a sector to a tier would cost (?sector=&tier=): billed NOW for the rest of the cycle, or AT_RENEWAL")
    public ResponseEntity<ApiResponse<SubscriptionService.Preview>> quote(@RequestParam String sector, @RequestParam String tier) {
        return ResponseEntity.ok(ApiResponse.success("Quote retrieved successfully", HttpStatus.OK,
                subscriptions.quote(CurrentUser.organisationId(), sector, tier)));
    }

    @PatchMapping("/billing/items/{sectorCode}")
    @PreAuthorize("@access.can('BILLING_MANAGE')")
    @Operation(summary = "Move a sector to another tier {version (the line's), tier}: up now with a proration invoice (its id in invoiceId), down at the renewal")
    public ResponseEntity<ApiResponse<SubscriptionService.BillingView>> changeTier(@PathVariable String sectorCode,
                                                                                   @RequestBody SubscriptionService.TierChange request) {
        return ResponseEntity.ok(ApiResponse.success("Tier changed", HttpStatus.OK,
                subscriptions.changeTier(CurrentUser.organisationId(), sectorCode, request)));
    }

    @PostMapping("/billing/items/{sectorCode}/cancel")
    @PreAuthorize("@access.can('BILLING_MANAGE')")
    @Operation(summary = "Cancel a sector at the end of its paid cycle or trial {version}")
    public ResponseEntity<ApiResponse<SubscriptionService.BillingView>> cancel(@PathVariable String sectorCode,
                                                                               @RequestBody SubscriptionService.VersionOnly request) {
        return ResponseEntity.ok(ApiResponse.success("Sector cancelled", HttpStatus.OK,
                subscriptions.cancel(CurrentUser.organisationId(), sectorCode, request)));
    }

    @PostMapping("/billing/items/{sectorCode}/resume")
    @PreAuthorize("@access.can('BILLING_MANAGE')")
    @Operation(summary = "Undo a cancellation, or bring back a cancelled sector (billed from today) {version}")
    public ResponseEntity<ApiResponse<SubscriptionService.BillingView>> resume(@PathVariable String sectorCode,
                                                                               @RequestBody SubscriptionService.VersionOnly request) {
        return ResponseEntity.ok(ApiResponse.success("Sector resumed", HttpStatus.OK,
                subscriptions.resume(CurrentUser.organisationId(), sectorCode, request)));
    }

    @PostMapping("/billing/coupon")
    @PreAuthorize("@access.can('BILLING_MANAGE')")
    @Operation(summary = "Apply a coupon to the next invoices {code}")
    public ResponseEntity<ApiResponse<SubscriptionService.BillingView>> applyCoupon(@RequestBody SubscriptionService.CouponIn request) {
        return ResponseEntity.ok(ApiResponse.success("Coupon applied", HttpStatus.OK, subscriptions.applyCoupon(CurrentUser.organisationId(), request)));
    }

    @DeleteMapping("/billing/coupon")
    @PreAuthorize("@access.can('BILLING_MANAGE')")
    @Operation(summary = "Take the coupon off (given back, to be applied again, when no invoice has used it yet)")
    public ResponseEntity<ApiResponse<SubscriptionService.BillingView>> removeCoupon() {
        return ResponseEntity.ok(ApiResponse.success("Coupon removed", HttpStatus.OK, subscriptions.removeCoupon(CurrentUser.organisationId())));
    }

    @GetMapping("/billing/invoices")
    @PreAuthorize("@access.can('BILLING_VIEW')")
    @Operation(summary = "Invoices (?status=DRAFT|OPEN|PAID|VOID|UNCOLLECTIBLE), newest first; counts by status and what is due by currency")
    public ResponseEntity<ApiResponse<InvoiceService.Invoices>> invoices(@RequestParam(required = false) Invoice.@Nullable Status status) {
        return ResponseEntity.ok(ApiResponse.success("Invoices retrieved successfully", HttpStatus.OK, invoices.list(CurrentUser.organisationId(), status)));
    }

    @GetMapping("/billing/invoices/{id}")
    @PreAuthorize("@access.can('BILLING_VIEW')")
    @Operation(summary = "An invoice with its lines, taxes and credit notes")
    public ResponseEntity<ApiResponse<InvoiceService.InvoiceView>> invoice(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Invoice retrieved successfully", HttpStatus.OK, invoices.get(CurrentUser.organisationId(), id)));
    }

    @GetMapping(value = "/billing/invoices/{id}/pdf", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize("@access.can('BILLING_VIEW')")
    @Operation(summary = "The invoice as a PDF (?disposition=inline)")
    public ResponseEntity<byte[]> pdf(@PathVariable UUID id, @RequestParam(required = false) @Nullable String disposition) {
        InvoiceService.Pdf pdf = invoices.pdf(CurrentUser.organisationId(), id);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_PDF);
        headers.setContentDisposition(("inline".equalsIgnoreCase(disposition) ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(pdf.fileName()).build());
        headers.setCacheControl("no-store");
        return new ResponseEntity<>(pdf.bytes(), headers, HttpStatus.OK);
    }
}
