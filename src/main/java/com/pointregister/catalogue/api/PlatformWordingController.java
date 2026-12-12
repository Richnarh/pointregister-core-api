package com.pointregister.catalogue.api;

import com.pointregister.catalogue.application.PlatformWordingService;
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

/** The platform console's editing of the public wording: sector features and landing page texts (platform staff only). */
@RestController
@NullMarked
@Tag(name = "Platform wording")
@RequestMapping("/platform")
public class PlatformWordingController {
    private final PlatformWordingService wording;

    public PlatformWordingController(PlatformWordingService wording) {
        this.wording = wording;
    }

    @GetMapping("/sector-features")
    @Operation(summary = "Every sector feature with its wording, order, whether it is shown, the sectors that list it and its version")
    public ResponseEntity<ApiResponse<List<PlatformWordingService.FeatureRow>>> features() {
        return ResponseEntity.ok(ApiResponse.success("Sector features retrieved", HttpStatus.OK, wording.features()));
    }

    @PutMapping("/sector-features/{code}")
    @Operation(summary = "Change a feature's wording (only what is sent) {title?, description?, sortOrder?, active?, version}")
    public ResponseEntity<ApiResponse<PlatformWordingService.FeatureRow>> saveFeature(@PathVariable String code,
                                                                                     @RequestBody(required = false) PlatformWordingService.@Nullable FeatureIn request,
                                                                                     HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Sector feature saved", HttpStatus.OK,
                wording.saveFeature(PlatformGuard.admin(http), code, request, http)));
    }

    @GetMapping("/landing-texts")
    @Operation(summary = "The landing page's texts with their versions")
    public ResponseEntity<ApiResponse<List<PlatformWordingService.TextRow>>> texts() {
        return ResponseEntity.ok(ApiResponse.success("Texts retrieved", HttpStatus.OK, wording.texts()));
    }

    @PutMapping("/landing-texts/{key}")
    @Operation(summary = "Change a landing page text {value, version}")
    public ResponseEntity<ApiResponse<PlatformWordingService.TextRow>> saveText(@PathVariable String key,
                                                                               @RequestBody(required = false) PlatformWordingService.@Nullable TextIn request,
                                                                               HttpServletRequest http) {
        return ResponseEntity.ok(ApiResponse.success("Text saved", HttpStatus.OK, wording.saveText(PlatformGuard.admin(http), key, request, http)));
    }
}
