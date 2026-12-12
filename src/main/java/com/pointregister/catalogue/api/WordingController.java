package com.pointregister.catalogue.api;

import com.pointregister.catalogue.application.PublicWording;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/** The public wording of the landing page: what each sector feature means, and the page's texts (no token). */
@RestController
@NullMarked
@Tag(name = "Sectors and categories")
public class WordingController {
    private final PublicWording wording;

    public WordingController(PublicWording wording) {
        this.wording = wording;
    }

    @GetMapping("/sector-features")
    @Operation(summary = "Each sector feature's title and sentence, active ones in order (public: the landing page's sector guide)")
    public ResponseEntity<ApiResponse<List<PublicWording.FeatureText>>> features() {
        return ResponseEntity.ok(ApiResponse.success("Sector features retrieved", HttpStatus.OK, wording.features()));
    }

    @GetMapping("/landing-texts")
    @Operation(summary = "The landing page's texts by key, e.g. sectors.title (public)")
    public ResponseEntity<ApiResponse<Map<String, String>>> texts() {
        return ResponseEntity.ok(ApiResponse.success("Texts retrieved", HttpStatus.OK, wording.texts()));
    }
}
