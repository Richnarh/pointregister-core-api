package com.pointregister.apikey.api;

import com.pointregister.apikey.application.ApiScopes;
import com.pointregister.exception.ApiError;
import io.swagger.v3.oas.annotations.Hidden;
import jakarta.servlet.http.HttpServletRequest;
import org.springdoc.webmvc.api.OpenApiWebMvcResource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * {@code GET /developer/openapi.json} (public): the v1 contract for integrations, limited to the routes an API key
 * can reach. Each operation carries {@code x-scope}, the scope it needs. Built from springdoc's document (in
 * production served only inside the API, at {@code /internal/openapi}) and kept once built.
 */
@RestController
@Hidden
public class DeveloperDocsController {
    private static final Set<String> METHODS = Set.of("get", "head", "post", "put", "patch", "delete");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ObjectProvider<OpenApiWebMvcResource> openApi;
    private final String docsPath;
    private volatile byte[] built;

    public DeveloperDocsController(ObjectProvider<OpenApiWebMvcResource> openApi,
                                   @Value("${springdoc.api-docs.path:/v3/api-docs}") String docsPath) {
        this.openApi = openApi;
        this.docsPath = docsPath;
    }

    @GetMapping(value = "/developer/openapi.json", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<byte[]> openapi(HttpServletRequest request) throws Exception {
        byte[] doc = built;
        if (doc == null) {
            OpenApiWebMvcResource resource = openApi.getIfAvailable();
            if (resource == null) {
                throw new ApiError(HttpStatus.SERVICE_UNAVAILABLE, "The developer contract is not available here.", "DOCS_UNAVAILABLE");
            }
            doc = forKeys(resource.openapiJson(request, docsPath, Locale.ENGLISH));
            built = doc;
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(doc);
    }

    /** The document with only the routes a key can reach, each operation marked with its scope. */
    static byte[] forKeys(byte[] source) {
        ObjectNode root = (ObjectNode) JSON.readTree(source);
        root.withObject("info").put("title", "Point Register API").put("version", "v1")
                .put("description", "The Point Register API for integrations. Authenticate with an API key: "
                        + "Authorization: Bearer pr_live_... Each operation's x-scope is the scope the key needs.");
        JsonNode paths = root.get("paths");
        ObjectNode kept = JSON.createObjectNode();
        if (paths instanceof ObjectNode p) {
            List<Map.Entry<String, JsonNode>> entries = new ArrayList<>(p.properties());
            for (Map.Entry<String, JsonNode> e : entries) {
                String path = e.getKey().startsWith("/api/v1/") ? e.getKey().substring("/api/v1".length()) : e.getKey();
                if (!(e.getValue() instanceof ObjectNode ops)) continue;
                ObjectNode keptOps = JSON.createObjectNode();
                for (Map.Entry<String, JsonNode> op : new ArrayList<>(ops.properties())) {
                    String method = op.getKey().toLowerCase(Locale.ROOT);
                    if (!METHODS.contains(method)) {
                        keptOps.set(op.getKey(), op.getValue());
                        continue;
                    }
                    ApiScopes.Need need = ApiScopes.need(method.toUpperCase(Locale.ROOT), path);
                    if (need.blocked() || !(op.getValue() instanceof ObjectNode operation)) continue;
                    operation.put("x-scope", need.scope());
                    // a report also needs read on what it reports on: every scope the call needs
                    var all = operation.putArray("x-scopes");
                    need.scopes().forEach(all::add);
                    keptOps.set(op.getKey(), operation);
                }
                if (keptOps.properties().stream().anyMatch(x -> METHODS.contains(x.getKey().toLowerCase(Locale.ROOT)))) {
                    kept.set(e.getKey(), keptOps);
                }
            }
        }
        root.set("paths", kept);
        // never a server taken from the request that first built the document (its Host header): clients use their
        // own base URL, https://<host>/api/v1
        root.remove("servers");
        pruneSchemas(root);
        ObjectNode schemes = root.withObject("components").withObject("securitySchemes");
        schemes.removeAll();
        schemes.withObject("apiKey").put("type", "http").put("scheme", "bearer").put("bearerFormat", "pr_live_<prefix>_<secret>");
        root.putArray("security").addObject().putArray("apiKey");
        return JSON.writeValueAsBytes(root);
    }

    private static final String SCHEMA_REF = "#/components/schemas/";

    /** Keeps only the schemas the kept operations use, directly or through other schemas. */
    static void pruneSchemas(ObjectNode root) {
        JsonNode components = root.get("components");
        if (!(components instanceof ObjectNode c) || !(c.get("schemas") instanceof ObjectNode schemas)) return;
        Set<String> used = new java.util.HashSet<>();
        java.util.ArrayDeque<String> todo = new java.util.ArrayDeque<>();
        refs(root.get("paths"), todo);
        while (!todo.isEmpty()) {
            String name = todo.pop();
            if (used.add(name) && schemas.get(name) != null) refs(schemas.get(name), todo);
        }
        for (String name : new ArrayList<>(schemas.propertyNames())) {
            if (!used.contains(name)) schemas.remove(name);
        }
    }

    private static void refs(JsonNode node, java.util.Deque<String> out) {
        if (node == null) return;
        if (node.isObject()) {
            JsonNode ref = node.get("$ref");
            if (ref != null && ref.isString() && ref.asString().startsWith(SCHEMA_REF)) {
                out.push(ref.asString().substring(SCHEMA_REF.length()));
            }
            for (Map.Entry<String, JsonNode> e : node.properties()) refs(e.getValue(), out);
        } else if (node.isArray()) {
            for (JsonNode child : node) refs(child, out);
        }
    }
}
