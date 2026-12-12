package com.pointregister.apikey.api;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class DeveloperDocsControllerTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void the_docs_are_for_keys_and_for_members_who_manage_keys_or_webhooks() {
        com.pointregister.access.application.AccessService access = org.mockito.Mockito.mock(com.pointregister.access.application.AccessService.class);
        // a member without either permission: 404, the docs are not revealed
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> DeveloperDocsController.requireReader(access))
                .isInstanceOfSatisfying(com.pointregister.exception.ApiError.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(org.springframework.http.HttpStatus.NOT_FOUND);
                    assertThat(e.getDetails()).isEqualTo("NOT_FOUND");
                });
        org.mockito.Mockito.when(access.can("WEBHOOK_MANAGE")).thenReturn(true);
        DeveloperDocsController.requireReader(access);
        org.mockito.Mockito.when(access.can("WEBHOOK_MANAGE")).thenReturn(false);
        org.mockito.Mockito.when(access.can("API_KEY_MANAGE")).thenReturn(true);
        DeveloperDocsController.requireReader(access);
    }

    @Test
    void only_key_routes_stay_each_with_its_scope() {
        String source = """
                {"openapi":"3.1.0","info":{"title":"x","version":"v1"},"servers":[{"url":"https://evil.example/api/v1"}],
                 "components":{"securitySchemes":{"bearer":{"type":"http","scheme":"bearer"}},
                   "schemas":{"A":{"type":"object","properties":{"b":{"$ref":"#/components/schemas/B"}}},"B":{"type":"object"},
                              "Login":{"type":"object"}}},
                 "paths":{
                   "/assets":{"get":{"summary":"list","responses":{"200":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/A"}}}}}},
                              "post":{"summary":"create"},"parameters":[]},
                   "/reports/finance/{type}":{"get":{"summary":"finance report"}},
                   "/api/v1/work-orders/{id}":{"patch":{"summary":"change"}},
                   "/members/{id}":{"get":{"summary":"one"},"patch":{"summary":"change"}},
                   "/auth/login":{"post":{"summary":"sign in","requestBody":{"content":{"application/json":{"schema":{"$ref":"#/components/schemas/Login"}}}}}},
                   "/exports":{"post":{"summary":"export"}},
                   "/api-keys":{"get":{"summary":"keys"}}
                 }}""";
        JsonNode doc = JSON.readTree(DeveloperDocsController.forKeys(source.getBytes(StandardCharsets.UTF_8)));
        JsonNode paths = doc.get("paths");
        assertThat(paths.get("/assets").get("get").get("x-scope").asString()).isEqualTo("register:read");
        assertThat(paths.get("/assets").get("post").get("x-scope").asString()).isEqualTo("register:write");
        assertThat(paths.get("/api/v1/work-orders/{id}").get("patch").get("x-scope").asString()).isEqualTo("maintenance:write");
        assertThat(paths.get("/members/{id}").has("get")).isTrue();
        assertThat(paths.get("/members/{id}").has("patch")).as("member changes are blocked for keys").isFalse();
        assertThat(paths.has("/auth/login")).isFalse();
        assertThat(paths.has("/api-keys")).isFalse();
        assertThat(doc.get("components").get("securitySchemes").has("bearer")).isFalse();
        assertThat(doc.get("components").get("securitySchemes").get("apiKey").get("scheme").asString()).isEqualTo("bearer");
        assertThat(doc.get("components").get("schemas").has("A")).isTrue();
        assertThat(doc.get("components").get("schemas").has("B")).as("used through A").isTrue();
        assertThat(doc.get("components").get("schemas").has("Login")).as("only a blocked route used it").isFalse();
        assertThat(doc.has("servers")).isFalse();
        assertThat(paths.has("/exports")).isFalse();
        assertThat(paths.get("/reports/finance/{type}").get("get").get("x-scopes").toString()).isEqualTo("[\"reports:read\",\"finance:read\"]");
        assertThat(doc.get("info").get("title").asString()).isEqualTo("Point Register API");
    }
}
