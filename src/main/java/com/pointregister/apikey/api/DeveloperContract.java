package com.pointregister.apikey.api;

import com.pointregister.exception.ApiError;
import jakarta.servlet.http.HttpServletRequest;
import org.springdoc.webmvc.api.OpenApiWebMvcResource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * The integration contract, built once from springdoc's document ({@link DeveloperDocsController#forKeys}) and kept:
 * served to keys and members ({@code /developer/openapi.json}) and through a live share link.
 */
@Component
class DeveloperContract {
    private final ObjectProvider<OpenApiWebMvcResource> openApi;
    private final String docsPath;
    private volatile byte[] built;

    DeveloperContract(ObjectProvider<OpenApiWebMvcResource> openApi, @Value("${springdoc.api-docs.path:/v3/api-docs}") String docsPath) {
        this.openApi = openApi;
        this.docsPath = docsPath;
    }

    /** 503 {@code DOCS_UNAVAILABLE} where springdoc is off. */
    byte[] get(HttpServletRequest request) throws Exception {
        byte[] doc = built;
        if (doc == null) {
            OpenApiWebMvcResource resource = openApi.getIfAvailable();
            if (resource == null) {
                throw new ApiError(HttpStatus.SERVICE_UNAVAILABLE, "The developer contract is not available here.", "DOCS_UNAVAILABLE");
            }
            doc = DeveloperDocsController.forKeys(resource.openapiJson(request, docsPath, Locale.ENGLISH));
            built = doc;
        }
        return doc;
    }
}
