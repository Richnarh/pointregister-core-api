package com.pointregister.billing.payment.api;

import com.pointregister.billing.payment.application.PaymentService;
import com.pointregister.billing.payment.application.PaystackWebhook;
import com.pointregister.billing.payment.domain.Payment;
import com.pointregister.utils.ApiResponse;
import com.pointregister.utils.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.Pageable;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/** Paying invoices: Paystack checkout and its verification, the payments and their receipts, the saved cards, Paystack's webhook. */
@RestController
@NullMarked
@Tag(name = "Billing payments")
public class PaymentController {
    private final PaymentService payments;
    private final PaystackWebhook webhook;

    public PaymentController(PaymentService payments, PaystackWebhook webhook) {
        this.payments = payments;
        this.webhook = webhook;
    }

    public record VersionRequest(@Nullable Long version) {
    }

    @PostMapping("/billing/invoices/{id}/checkout")
    @PreAuthorize("@access.can('BILLING_MANAGE')")
    @Operation(summary = "Pay an open invoice with Paystack (card or mobile money): the page to send the payer to (authorizationUrl), or the "
            + "accessCode and publicKey for the inline checkout; reference is the payment's id. 409 INVOICE_NOT_OPEN, NOTHING_DUE; "
            + "502 PAYMENT_PROVIDER_ERROR; 503 PAYMENTS_UNAVAILABLE")
    public ResponseEntity<ApiResponse<PaymentService.Checkout>> checkout(@PathVariable UUID id) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Payment started", HttpStatus.CREATED,
                payments.checkout(CurrentUser.organisationId(), id)));
    }

    @GetMapping("/billing/payments/{reference}/verify")
    @PreAuthorize("@access.can('BILLING_VIEW')")
    @Operation(summary = "Where a payment stands, asked of Paystack (the page Paystack sends the payer back to calls it with ?reference=): "
            + "SUCCEEDED, FAILED or still PENDING")
    public ResponseEntity<ApiResponse<PaymentService.PaymentView>> verify(@PathVariable String reference) {
        return ResponseEntity.ok(ApiResponse.success("Payment checked", HttpStatus.OK, payments.verify(CurrentUser.organisationId(), reference)));
    }

    @GetMapping("/billing/payments")
    @PreAuthorize("@access.can('BILLING_VIEW')")
    @Operation(summary = "Payments (?invoiceId=&status=PENDING|SUCCEEDED|FAILED&page=&size=), newest first; counts by status and what was "
            + "paid by currency")
    public ResponseEntity<ApiResponse<PaymentService.Payments>> list(@RequestParam(required = false) @Nullable UUID invoiceId,
                                                                     @RequestParam(required = false) Payment.@Nullable Status status,
                                                                     Pageable pageable) {
        return ResponseEntity.ok(ApiResponse.success("Payments retrieved successfully", HttpStatus.OK,
                payments.list(CurrentUser.organisationId(), invoiceId, status, pageable)));
    }

    @GetMapping("/billing/payments/{id}")
    @PreAuthorize("@access.can('BILLING_VIEW')")
    @Operation(summary = "A payment")
    public ResponseEntity<ApiResponse<PaymentService.PaymentView>> get(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Payment retrieved successfully", HttpStatus.OK, payments.get(CurrentUser.organisationId(), id)));
    }

    @GetMapping(value = "/billing/payments/{id}/receipt", produces = MediaType.APPLICATION_PDF_VALUE)
    @PreAuthorize("@access.can('BILLING_VIEW')")
    @Operation(summary = "The receipt of a payment that went through, as a PDF (?disposition=inline). 409 PAYMENT_NOT_SUCCEEDED")
    public ResponseEntity<byte[]> receipt(@PathVariable UUID id, @RequestParam(required = false) @Nullable String disposition) {
        PaymentService.Pdf pdf = payments.receipt(CurrentUser.organisationId(), id);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_PDF);
        headers.setContentDisposition(("inline".equalsIgnoreCase(disposition) ? ContentDisposition.inline() : ContentDisposition.attachment())
                .filename(pdf.fileName()).build());
        headers.setCacheControl("no-store");
        return new ResponseEntity<>(pdf.bytes(), headers, HttpStatus.OK);
    }

    @GetMapping("/billing/cards")
    @PreAuthorize("@access.can('BILLING_VIEW')")
    @Operation(summary = "The saved cards (saved by paying with a card), the default first: renewals charge the default one")
    public ResponseEntity<ApiResponse<List<PaymentService.CardView>>> cards() {
        return ResponseEntity.ok(ApiResponse.success("Cards retrieved successfully", HttpStatus.OK, payments.cardViews(CurrentUser.organisationId())));
    }

    @DeleteMapping("/billing/cards/{id}")
    @PreAuthorize("@access.can('BILLING_MANAGE')")
    @Operation(summary = "Remove a saved card (?version=): it is never charged again; the newest other card becomes the default")
    public ResponseEntity<ApiResponse<List<PaymentService.CardView>>> removeCard(@PathVariable UUID id,
                                                                                @RequestParam(required = false) @Nullable Long version) {
        return ResponseEntity.ok(ApiResponse.success("Card removed", HttpStatus.OK, payments.removeCard(CurrentUser.organisationId(), id, version)));
    }

    @PostMapping("/billing/cards/{id}/default")
    @PreAuthorize("@access.can('BILLING_MANAGE')")
    @Operation(summary = "Make a saved card the one renewals charge {version}")
    public ResponseEntity<ApiResponse<List<PaymentService.CardView>>> makeDefault(@PathVariable UUID id, @RequestBody VersionRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Default card set", HttpStatus.OK,
                payments.makeDefault(CurrentUser.organisationId(), id, request.version())));
    }

    // ---- Paystack's webhook (no sign-in; the signature is the permission)

    @PostMapping("/billing/paystack/webhook")
    @Operation(summary = "Paystack's events, signed with x-paystack-signature (HMAC-SHA512 of the body with the secret key). Each event is taken "
            + "once and every charge is verified with Paystack before it changes anything")
    public ResponseEntity<ApiResponse<Void>> paystack(@RequestBody byte[] body,
                                                      @RequestHeader(value = "x-paystack-signature", required = false) @Nullable String signature) {
        webhook.receive(body, signature);
        return ResponseEntity.ok(ApiResponse.success("Received", HttpStatus.OK, null));
    }
}
