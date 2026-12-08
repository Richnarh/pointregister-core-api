package com.pointregister.billing.payment.api;

import com.pointregister.billing.payment.application.PaymentService;
import com.pointregister.billing.payment.application.PlatformPaymentService;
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
import java.time.LocalDate;
import java.util.UUID;

/** The platform console's payments: bank transfers marked paid, and the billing summary (platform staff only). */
@RestController
@NullMarked
@Tag(name = "Platform billing")
@RequestMapping("/platform/billing")
public class PlatformPaymentController {
    private final PlatformPaymentService payments;

    public PlatformPaymentController(PlatformPaymentService payments) {
        this.payments = payments;
    }

    public record MarkPaidRequest(@Nullable String reference, @Nullable LocalDate paidOn, @Nullable BigDecimal amount) {
    }

    @PostMapping("/invoices/{id}/mark-paid")
    @Operation(summary = "Record a bank transfer that paid an open invoice {reference, paidOn (default today), amount (what is due)}. "
            + "400 REFERENCE_REQUIRED, AMOUNT_INVALID, DATE_IN_FUTURE, PAYMENT_AMOUNT_MISMATCH; 409 INVOICE_NOT_OPEN")
    public ResponseEntity<ApiResponse<PaymentService.PaymentView>> markPaid(@PathVariable UUID id, @RequestBody MarkPaidRequest request,
                                                                            HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Invoice marked paid", HttpStatus.OK,
                payments.markPaid(PlatformGuard.admin(http), id, request.reference(), request.paidOn(), request.amount(), http)));
    }

    @GetMapping("/summary")
    @Operation(summary = "MRR and ARR by currency, active lines by sector and tier, trials (active, ending in 7 days, converted over 90 days), "
            + "failed payments over 30 days, organisations past due and revenue by month for 12 months")
    public ResponseEntity<ApiResponse<PlatformPaymentService.Summary>> summary() {
        return ResponseEntity.ok(ApiResponse.success("Billing summary retrieved", HttpStatus.OK, payments.summary()));
    }
}
