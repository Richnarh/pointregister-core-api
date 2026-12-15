package com.pointregister.billing.api;

import com.pointregister.billing.application.EnquiryService;
import com.pointregister.exception.RateLimited;
import com.pointregister.identity.application.RateLimiter;
import com.pointregister.utils.ApiResponse;
import com.pointregister.utils.CurrentUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.jspecify.annotations.NullMarked;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.UUID;

/** Sales and custom-work enquiries: the public form (landing page) and the signed-in one (Billing's Talk to sales). */
@RestController
@NullMarked
@Tag(name = "Billing")
public class EnquiryController {
    private final EnquiryService enquiries;
    private final RateLimiter limiter;
    private final int perHour;

    public EnquiryController(EnquiryService enquiries, RateLimiter limiter, @Value("${billing.enquiries-per-hour:5}") int perHour) {
        this.enquiries = enquiries;
        this.limiter = limiter;
        this.perHour = perHour;
    }

    @PostMapping("/enquiries")
    @Operation(summary = "Send a sales or custom-work enquiry (public; 5 an hour per network) {type (ENTERPRISE, CUSTOM_WORK, OTHER), name, "
            + "email, phone?, organisationName?, sectors?, assetCount?, branchCount?, message, contactTime?, source?, website (leave empty), "
            + "elapsedMs (how long the form was open, measured in the browser)}: answers {reference}")
    public ResponseEntity<ApiResponse<EnquiryService.Received>> submit(@RequestBody EnquiryService.EnquiryIn request, HttpServletRequest http) {
        limit(http);
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Enquiry received", HttpStatus.CREATED,
                enquiries.submit(request, null)));
    }

    @PostMapping("/billing/enquiries")
    @PreAuthorize("@access.can('BILLING_VIEW')")
    @Operation(summary = "Send an enquiry from the organisation (Talk to sales); as POST /enquiries, linked to the organisation")
    public ResponseEntity<ApiResponse<EnquiryService.Received>> submitSignedIn(@RequestBody EnquiryService.EnquiryIn request, HttpServletRequest http) {
        limit(http);
        UUID org = CurrentUser.organisationId();
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success("Enquiry received", HttpStatus.CREATED,
                enquiries.submit(request, org)));
    }

    private void limit(HttpServletRequest http) {
        try {
            limiter.consume(RateLimiter.bucket("enquiry", http.getRemoteAddr()), perHour, Duration.ofHours(1),
                    "Too many enquiries from this network. Try again later.");
        } catch (RateLimited e) {
            throw new RateLimited(e.getMessage(), e.getRetryAfterSeconds(), "ENQUIRY_RATE_LIMITED");
        }
    }
}
