package com.pointregister.billing.api;

import com.pointregister.billing.application.EnquiryService;
import com.pointregister.billing.application.InvoiceService;
import com.pointregister.billing.application.PlatformPricingService;
import com.pointregister.billing.application.SubscriptionService;
import com.pointregister.platform.PlatformGuard;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/**
 * The platform console's pricing: the one-off charge catalogue, agreed prices, manual invoices, applying a coupon,
 * moving a sector to a quoted tier, and the sales enquiries (platform staff only).
 */
@RestController
@NullMarked
@Tag(name = "Platform billing")
@RequestMapping("/platform")
public class PlatformPricingController {
    private final PlatformPricingService pricing;
    private final EnquiryService enquiries;

    public PlatformPricingController(PlatformPricingService pricing, EnquiryService enquiries) {
        this.pricing = pricing;
        this.enquiries = enquiries;
    }

    // ---- one-off charges

    @GetMapping("/billing/one-off-charges")
    @Operation(summary = "The one-off charge catalogue (setup, labels, training, custom work); defaultUnitPrice null: quoted")
    public ResponseEntity<ApiResponse<List<PlatformPricingService.ChargeRow>>> charges() {
        return ResponseEntity.ok(ApiResponse.success("Charges retrieved", HttpStatus.OK, pricing.charges()));
    }

    @PostMapping("/billing/one-off-charges")
    @Operation(summary = "Add a charge {code, name, description?, unit (EACH, DAY, FIXED), defaultUnitPrice?, currency?, taxable?, active?}")
    public ResponseEntity<ApiResponse<List<PlatformPricingService.ChargeRow>>> createCharge(@RequestBody PlatformPricingService.ChargeIn request,
                                                                                          HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Charge added", HttpStatus.CREATED,
                pricing.createCharge(PlatformGuard.admin(http), request, http)));
    }

    @PatchMapping("/billing/one-off-charges/{code}")
    @Operation(summary = "Change a charge {name?, description?, unit?, defaultUnitPrice?, clearPrice?, currency?, taxable?, active?, version}")
    public ResponseEntity<ApiResponse<List<PlatformPricingService.ChargeRow>>> updateCharge(@PathVariable String code,
                                                                                          @RequestBody PlatformPricingService.ChargeIn request,
                                                                                          HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Charge saved", HttpStatus.OK, pricing.updateCharge(PlatformGuard.admin(http), code, request, http)));
    }

    // ---- manual invoices

    @PostMapping("/organisations/{id}/invoices")
    @Operation(summary = "Make a manual invoice as a draft {lines: [{chargeCode, description?, quantity?, unitPrice?, lineDiscount?}]}")
    public ResponseEntity<ApiResponse<InvoiceService.InvoiceView>> createInvoice(@PathVariable UUID id,
                                                                                @RequestBody PlatformPricingService.ManualInvoiceIn request,
                                                                                HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Draft invoice made", HttpStatus.CREATED,
                pricing.createManualInvoice(PlatformGuard.admin(http), id, request, http)));
    }

    @PostMapping("/billing/invoices/{id}/send")
    @Operation(summary = "Send a draft invoice: it gets its number, becomes open (due in 14 days) and the owner is told")
    public ResponseEntity<ApiResponse<InvoiceService.InvoiceView>> sendInvoice(@PathVariable UUID id, HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Invoice sent", HttpStatus.OK, pricing.sendInvoice(PlatformGuard.admin(http), id, http)));
    }

    // ---- agreed prices

    @GetMapping("/organisations/{id}/price-agreements")
    @Operation(summary = "The organisation's agreed prices, newest first")
    public ResponseEntity<ApiResponse<List<PlatformPricingService.AgreementRow>>> agreements(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Agreements retrieved", HttpStatus.OK, pricing.agreements(id)));
    }

    @PostMapping("/organisations/{id}/price-agreements")
    @Operation(summary = "Agree a price {sectorCode? (none: every sector), tierCode, interval, amount, currency?, startsOn, endsOn?, "
            + "allowDiscounts?, reference?, note?}")
    public ResponseEntity<ApiResponse<List<PlatformPricingService.AgreementRow>>> createAgreement(@PathVariable UUID id,
                                                                                                @RequestBody PlatformPricingService.AgreementIn request,
                                                                                                HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Agreement saved", HttpStatus.CREATED,
                pricing.createAgreement(PlatformGuard.admin(http), id, request, http)));
    }

    @PostMapping("/price-agreements/{id}/end")
    @Operation(summary = "End an agreed price today {reason?}: the next renewal is at the list price")
    public ResponseEntity<ApiResponse<List<PlatformPricingService.AgreementRow>>> endAgreement(@PathVariable UUID id,
                                                                                             @RequestBody(required = false)
                                                                                             PlatformPricingService.@Nullable EndAgreement request,
                                                                                             HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Agreement ended", HttpStatus.OK, pricing.endAgreement(PlatformGuard.admin(http), id, request, http)));
    }

    // ---- coupon and tier

    @GetMapping("/organisations/{id}/billing")
    @Operation(summary = "The organisation's subscription: lines (with their versions), coupon, interval; empty when no sector is enabled")
    public ResponseEntity<ApiResponse<SubscriptionService.BillingView>> billing(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Subscription retrieved", HttpStatus.OK, pricing.billing(id)));
    }

    @PostMapping("/organisations/{id}/coupon")
    @Operation(summary = "Apply a coupon to the organisation {code} (a platform-only one too, e.g. FOUNDING30)")
    public ResponseEntity<ApiResponse<SubscriptionService.BillingView>> applyCoupon(@PathVariable UUID id,
                                                                                   @RequestBody PlatformPricingService.CouponApply request,
                                                                                   HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Coupon applied", HttpStatus.OK, pricing.applyCoupon(PlatformGuard.admin(http), id, request, http)));
    }

    @PostMapping("/organisations/{id}/items/{sector}/tier")
    @Operation(summary = "Move a sector to a tier {version, tier}: a quoted tier (Enterprise) too")
    public ResponseEntity<ApiResponse<SubscriptionService.BillingView>> setTier(@PathVariable UUID id, @PathVariable String sector,
                                                                               @RequestBody SubscriptionService.TierChange request,
                                                                               HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Tier set", HttpStatus.OK, pricing.setTier(PlatformGuard.admin(http), id, sector, request, http)));
    }

    // ---- enquiries

    @GetMapping("/enquiries")
    @Operation(summary = "Sales and custom-work enquiries, newest first (?status=NEW|CONTACTED|QUOTED|WON|LOST&type=&q=)")
    public ResponseEntity<ApiResponse<List<EnquiryService.EnquiryRow>>> enquiries(@RequestParam(required = false) @Nullable String status,
                                                                                 @RequestParam(required = false) @Nullable String type,
                                                                                 @RequestParam(required = false) @Nullable String q) {
        return ResponseEntity.ok(ApiResponse.success("Enquiries retrieved", HttpStatus.OK, enquiries.list(status, type, q)));
    }

    @GetMapping("/enquiries/{id}")
    @Operation(summary = "An enquiry")
    public ResponseEntity<ApiResponse<EnquiryService.EnquiryRow>> enquiry(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Enquiry retrieved", HttpStatus.OK, enquiries.get(id)));
    }

    @PatchMapping("/enquiries/{id}")
    @Operation(summary = "Follow an enquiry up {status?, owner?, notes?, followUpOn?, clearFollowUp?, version}")
    public ResponseEntity<ApiResponse<EnquiryService.EnquiryRow>> updateEnquiry(@PathVariable UUID id, @RequestBody EnquiryService.EnquiryPatch request,
                                                                               HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Enquiry saved", HttpStatus.OK, enquiries.update(PlatformGuard.admin(http), id, request, http)));
    }
}
