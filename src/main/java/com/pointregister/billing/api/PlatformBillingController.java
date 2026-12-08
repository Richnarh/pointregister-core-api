package com.pointregister.billing.api;

import com.pointregister.billing.application.InvoiceService;
import com.pointregister.billing.application.PlatformBillingService;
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

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** The platform console's billing: tiers, prices, coupons, settings and every organisation's invoices (platform staff only). */
@RestController
@NullMarked
@Tag(name = "Platform billing")
@RequestMapping("/platform/billing")
public class PlatformBillingController {
    private final PlatformBillingService billing;

    public PlatformBillingController(PlatformBillingService billing) {
        this.billing = billing;
    }

    public record VoidRequest(@Nullable String reason) {
    }

    public record CreditNoteRequest(@Nullable BigDecimal amount, @Nullable String reason) {
    }

    @GetMapping("/tiers")
    @Operation(summary = "The tiers with their asset and storage limits")
    public ResponseEntity<ApiResponse<List<PlatformBillingService.TierRow>>> tiers() {
        return ResponseEntity.ok(ApiResponse.success("Tiers retrieved", HttpStatus.OK, billing.tiers()));
    }

    @PutMapping("/tiers")
    @Operation(summary = "Add a tier or change one {code, name?, assetLimit?, noAssetLimit?, storageMb?, sectorCodes?, free?, sortOrder?, active?, "
            + "version (when changing)}")
    public ResponseEntity<ApiResponse<List<PlatformBillingService.TierRow>>> saveTier(@RequestBody PlatformBillingService.TierIn request,
                                                                                     HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Tier saved", HttpStatus.OK, billing.saveTier(PlatformGuard.admin(http), request, http)));
    }

    @GetMapping("/prices")
    @Operation(summary = "The prices in force (?all=true: with the retired ones)")
    public ResponseEntity<ApiResponse<List<PlatformBillingService.PriceRow>>> prices(@RequestParam(defaultValue = "false") boolean all) {
        return ResponseEntity.ok(ApiResponse.success("Prices retrieved", HttpStatus.OK, billing.prices(all)));
    }

    @PostMapping("/prices")
    @Operation(summary = "Set a sector's price on a tier {sectorCode, tierCode, interval (MONTHLY, YEARLY), amount, currency?}: it replaces the one "
            + "in force from each line's next renewal")
    public ResponseEntity<ApiResponse<List<PlatformBillingService.PriceRow>>> setPrice(@RequestBody PlatformBillingService.PriceIn request,
                                                                                      HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Price set", HttpStatus.OK, billing.setPrice(PlatformGuard.admin(http), request, http)));
    }

    @DeleteMapping("/prices/{id}")
    @Operation(summary = "Retire a price")
    public ResponseEntity<ApiResponse<List<PlatformBillingService.PriceRow>>> retirePrice(@PathVariable UUID id, HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Price retired", HttpStatus.OK, billing.retirePrice(PlatformGuard.admin(http), id, http)));
    }

    @GetMapping("/coupons")
    @Operation(summary = "The coupons with how often each was redeemed")
    public ResponseEntity<ApiResponse<List<PlatformBillingService.CouponRow>>> coupons() {
        return ResponseEntity.ok(ApiResponse.success("Coupons retrieved", HttpStatus.OK, billing.coupons()));
    }

    @PostMapping("/coupons")
    @Operation(summary = "Create a coupon {code, description?, percentOff | amountOff + currency, duration (ONCE, REPEATING + durationCycles, "
            + "FOREVER), sectorCodes?, maxRedemptions?, redeemBy?, active?}")
    public ResponseEntity<ApiResponse<List<PlatformBillingService.CouponRow>>> createCoupon(@RequestBody PlatformBillingService.CouponIn request,
                                                                                           HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Coupon created", HttpStatus.CREATED,
                billing.saveCoupon(PlatformGuard.admin(http), null, request, http)));
    }

    @PatchMapping("/coupons/{id}")
    @Operation(summary = "Change a coupon's description, sectors, maximum, last day or whether it is active {version, ...}")
    public ResponseEntity<ApiResponse<List<PlatformBillingService.CouponRow>>> changeCoupon(@PathVariable UUID id,
                                                                                           @RequestBody PlatformBillingService.CouponIn request,
                                                                                           HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Coupon saved", HttpStatus.OK, billing.saveCoupon(PlatformGuard.admin(http), id, request, http)));
    }

    @GetMapping("/settings")
    @Operation(summary = "The billing settings: multi-sector discount steps, grace days, VAT and its taxes, bank details, TIN")
    public ResponseEntity<ApiResponse<PlatformBillingService.Settings>> settings() {
        return ResponseEntity.ok(ApiResponse.success("Settings retrieved", HttpStatus.OK, billing.settings()));
    }

    @PutMapping("/settings")
    @Operation(summary = "Change the billing settings (only what is sent) {discountSteps?: \"10,15,20\", graceDays?, vatEnabled?, "
            + "taxes?: [{name, rate}], bankDetails?, tin?}")
    public ResponseEntity<ApiResponse<PlatformBillingService.Settings>> saveSettings(@RequestBody PlatformBillingService.SettingsIn request,
                                                                                    HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Settings saved", HttpStatus.OK, billing.saveSettings(PlatformGuard.admin(http), request, http)));
    }

    @GetMapping("/invoices")
    @Operation(summary = "Every organisation's invoices (?status=&organisationId=), newest first, at most 500")
    public ResponseEntity<ApiResponse<List<PlatformBillingService.InvoiceRow>>> invoices(@RequestParam(required = false) @Nullable String status,
                                                                                        @RequestParam(required = false) @Nullable UUID organisationId) {
        return ResponseEntity.ok(ApiResponse.success("Invoices retrieved", HttpStatus.OK, billing.invoices(status, organisationId)));
    }

    @GetMapping("/invoices/{id}")
    @Operation(summary = "An invoice with its lines and credit notes")
    public ResponseEntity<ApiResponse<InvoiceService.InvoiceView>> invoice(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Invoice retrieved", HttpStatus.OK, billing.invoice(id)));
    }

    @PostMapping("/invoices/{id}/void")
    @Operation(summary = "Void an open invoice {reason}")
    public ResponseEntity<ApiResponse<InvoiceService.InvoiceView>> voidInvoice(@PathVariable UUID id, @RequestBody VoidRequest request,
                                                                               HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Invoice voided", HttpStatus.OK,
                billing.voidInvoice(PlatformGuard.admin(http), id, request.reason(), http)));
    }

    @PostMapping("/invoices/{id}/credit-notes")
    @Operation(summary = "Give a credit against a paid invoice {amount, reason}: used on the organisation's next invoices")
    public ResponseEntity<ApiResponse<InvoiceService.CreditNoteView>> creditNote(@PathVariable UUID id, @RequestBody CreditNoteRequest request,
                                                                                 HttpServletRequest http) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Credit note issued", HttpStatus.CREATED,
                billing.creditNote(PlatformGuard.admin(http), id, request.amount(), request.reason(), http)));
    }
}
