package com.pointregister.privacy.api;

import com.pointregister.privacy.application.LegalDocuments;
import com.pointregister.utils.ApiResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.jspecify.annotations.NullMarked;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.List;

/**
 * The public legal page (no sign-in): the Terms of Service, which summarise privacy, cookies and the processing of
 * customer data. Every version stays readable; the current one is the newest in effect. The withdrawn privacy, cookies
 * and dpa answer 404. Cached 10 minutes.
 */
@RestController
@NullMarked
@Tag(name = "Legal")
@RequestMapping("/legal")
public class LegalController {
    private static final CacheControl CACHE = CacheControl.maxAge(Duration.ofMinutes(10)).cachePublic();

    private final LegalDocuments documents;

    public LegalController(LegalDocuments documents) {
        this.documents = documents;
    }

    @GetMapping("/{type}")
    @Operation(summary = "The version of the terms in force (markdown); privacy, cookies and dpa are withdrawn (404)")
    public ResponseEntity<ApiResponse<LegalDocuments.DocumentView>> current(@PathVariable String type) {
        return ResponseEntity.ok().cacheControl(CACHE).body(ApiResponse.success("Document retrieved", HttpStatus.OK, documents.current(type)));
    }

    @GetMapping("/{type}/versions")
    @Operation(summary = "Every published version, newest first, with its summary of changes")
    public ResponseEntity<ApiResponse<List<LegalDocuments.VersionRef>>> versions(@PathVariable String type) {
        return ResponseEntity.ok().cacheControl(CACHE).body(ApiResponse.success("Versions retrieved", HttpStatus.OK, documents.versions(type)));
    }

    @GetMapping("/{type}/versions/{version}")
    @Operation(summary = "One published version")
    public ResponseEntity<ApiResponse<LegalDocuments.DocumentView>> version(@PathVariable String type, @PathVariable String version) {
        return ResponseEntity.ok().cacheControl(CACHE).body(ApiResponse.success("Document retrieved", HttpStatus.OK, documents.version(type, version)));
    }

    @GetMapping("/{type}/versions/{version}/pdf")
    @Operation(summary = "One published version as a PDF")
    public ResponseEntity<byte[]> pdf(@PathVariable String type, @PathVariable String version) {
        byte[] pdf = documents.pdf(type, version);
        String name = "point-register-" + type.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z]", "") + "-"
                + version.replaceAll("[^0-9A-Za-z.-]", "") + ".pdf";
        return ResponseEntity.ok().cacheControl(CACHE).contentType(MediaType.APPLICATION_PDF)
                .header("Content-Disposition", ContentDisposition.attachment().filename(name).build().toString())
                .body(pdf);
    }
}
