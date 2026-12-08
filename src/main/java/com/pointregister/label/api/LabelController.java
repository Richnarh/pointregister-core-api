package com.pointregister.label.api;

import com.pointregister.asset.application.AssetService.AssetView;
import com.pointregister.label.application.LabelService;
import com.pointregister.label.application.LabelSheet;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/** Asset label sheets (PDF) and scan lookup. */
@RestController
@NullMarked
@Tag(name = "Labels and scan")
public class LabelController {
    private final LabelService labels;
    private final com.pointregister.identity.application.UsageLimits limits;

    public LabelController(LabelService labels, com.pointregister.identity.application.UsageLimits limits) {
        this.labels = labels;
        this.limits = limits;
    }

    /**
     * {@code layout}: A4_3X8 (default), A4_2X7, THERMAL_50X25 or THERMAL_62X29; {@code symbol}: QR (default) or
     * CODE128; {@code skip}: label positions already used on the first A4 sheet. An asset listed twice gets one label.
     * {@code templateId}: a label template (else the organisation's default, else the standard label); a layout or
     * symbol sent wins over the template's.
     * Send {@code Accept: application/pdf, application/json}: errors are JSON.
     */
    public record LabelRequest(@NotEmpty @Size(max = 500) List<UUID> assetIds, LabelSheet.@Nullable Layout layout,
                               LabelSheet.@Nullable Symbol symbol, @Nullable @Min(0) @Max(23) Integer skip, @Nullable UUID templateId) {
    }

    @PostMapping(value = "/labels", produces = {MediaType.APPLICATION_PDF_VALUE, MediaType.APPLICATION_JSON_VALUE})
    @PreAuthorize("@access.can('LABEL_PRINT')")
    @Operation(summary = "Labels for these assets as a PDF (A4 sheets or thermal labels; QR code or Code 128), with a label template "
            + "{templateId} or the default one. 404 TEMPLATE_NOT_FOUND")
    public ResponseEntity<byte[]> print(@Valid @RequestBody LabelRequest request) {
        limits.labels();
        LabelService.Pdf pdf = labels.print(request.assetIds(), request.templateId(), request.layout(), request.symbol(),
                request.skip() == null ? 0 : request.skip());
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename("asset-labels.pdf").build().toString())
                .header("X-Label-Count", String.valueOf(pdf.labels()))
                .header("X-Page-Count", String.valueOf(pdf.pages()))
                .body(pdf.content());
    }

    @GetMapping("/scan/{code}")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The assets a scanned code stands for (more than one when codes are unique per sector or branch)")
    public ResponseEntity<ApiResponse<List<AssetView>>> scan(@PathVariable String code) {
        return ResponseEntity.ok(ApiResponse.success("Assets found", HttpStatus.OK, labels.scan(code)));
    }

    @GetMapping("/scan")
    @PreAuthorize("@access.can('ASSET_VIEW')")
    @Operation(summary = "The same, for a code with a slash or the whole URL a label's QR code holds (?value=)")
    public ResponseEntity<ApiResponse<List<AssetView>>> scanValue(@RequestParam(value = "value", required = false) @Nullable String value) {
        return ResponseEntity.ok(ApiResponse.success("Assets found", HttpStatus.OK, labels.scan(value)));
    }
}
