package com.pointregister.label.api;

import com.pointregister.label.application.LabelSheet;
import com.pointregister.label.application.LabelTemplateService;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/** The organisation's label templates: read by whoever prints labels, changed with LABEL_TEMPLATE_MANAGE. */
@RestController
@NullMarked
@Tag(name = "Labels and scan")
@RequestMapping("/label-templates")
public class LabelTemplateController {
    private final LabelTemplateService templates;

    public LabelTemplateController(LabelTemplateService templates) {
        this.templates = templates;
    }

    /**
     * {@code lines}: 1 to 4 of ORGANISATION, NAME, CODE (required), BRANCH_CATEGORY, BRANCH, CATEGORY, LOCATION, TAG_CODE,
     * SECTOR or field:&lt;key&gt;, top to bottom. On a change, what is left out stays as it is.
     */
    public record TemplateRequest(@Nullable String name, LabelSheet.@Nullable Layout layout, LabelSheet.@Nullable Symbol symbol,
                                  @Nullable Boolean showLogo, @Nullable List<String> lines, @Nullable Boolean isDefault, @Nullable Long version) {
        LabelTemplateService.TemplateInput input() {
            return new LabelTemplateService.TemplateInput(name, layout, symbol, showLogo, lines, isDefault, version);
        }
    }

    public record VersionRequest(@Nullable Long version) {
    }

    @GetMapping
    @PreAuthorize("@access.can('LABEL_PRINT')")
    @Operation(summary = "The label templates, the default first")
    public ResponseEntity<ApiResponse<List<LabelTemplateService.TemplateView>>> list() {
        return ResponseEntity.ok(ApiResponse.success("Label templates retrieved successfully", HttpStatus.OK, templates.list()));
    }

    @GetMapping("/lines")
    @PreAuthorize("@access.can('LABEL_PRINT')")
    @Operation(summary = "The lines a template may print: the fixed ones, then field:<key> for each field of the organisation's sectors")
    public ResponseEntity<ApiResponse<List<LabelTemplateService.LineOption>>> lines() {
        return ResponseEntity.ok(ApiResponse.success("Label lines retrieved successfully", HttpStatus.OK, templates.lineOptions()));
    }

    @PostMapping
    @PreAuthorize("@access.can('LABEL_TEMPLATE_MANAGE')")
    @Operation(summary = "Add a label template {name, layout (A4_3X8), symbol (QR), showLogo, lines (the standard four), isDefault}; the "
            + "first one is the default. 400 NAME_REQUIRED, NAME_TOO_LONG, LINES_INVALID, TOO_MANY_TEMPLATES; 409 TEMPLATE_NAME_TAKEN")
    public ResponseEntity<ApiResponse<LabelTemplateService.TemplateView>> create(@RequestBody TemplateRequest request) {
        return new ResponseEntity<>(ApiResponse.success("Label template created", HttpStatus.CREATED, templates.create(request.input())),
                HttpStatus.CREATED);
    }

    @GetMapping("/{id}")
    @PreAuthorize("@access.can('LABEL_PRINT')")
    @Operation(summary = "A label template. 404 TEMPLATE_NOT_FOUND")
    public ResponseEntity<ApiResponse<LabelTemplateService.TemplateView>> get(@PathVariable UUID id) {
        return ResponseEntity.ok(ApiResponse.success("Label template retrieved successfully", HttpStatus.OK, templates.get(id)));
    }

    @PatchMapping("/{id}")
    @PreAuthorize("@access.can('LABEL_TEMPLATE_MANAGE')")
    @Operation(summary = "Change a label template {version, ...}. 404 TEMPLATE_NOT_FOUND; 409 VERSION_CONFLICT, TEMPLATE_NAME_TAKEN")
    public ResponseEntity<ApiResponse<LabelTemplateService.TemplateView>> update(@PathVariable UUID id, @RequestBody TemplateRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Label template updated", HttpStatus.OK, templates.update(id, request.input())));
    }

    @PostMapping("/{id}/default")
    @PreAuthorize("@access.can('LABEL_TEMPLATE_MANAGE')")
    @Operation(summary = "Make it the template prints use when they name none {version}")
    public ResponseEntity<ApiResponse<LabelTemplateService.TemplateView>> makeDefault(@PathVariable UUID id, @RequestBody VersionRequest request) {
        return ResponseEntity.ok(ApiResponse.success("Default label template set", HttpStatus.OK, templates.makeDefault(id, request.version())));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("@access.can('LABEL_TEMPLATE_MANAGE')")
    @Operation(summary = "Remove a label template (?version=)")
    public ResponseEntity<ApiResponse<Void>> delete(@PathVariable UUID id, @RequestParam(required = false) @Nullable Long version) {
        templates.delete(id, version);
        return ResponseEntity.ok(ApiResponse.success("Label template removed", HttpStatus.OK, null));
    }
}
