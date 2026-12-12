package com.pointregister.apikey.application;

import com.pointregister.exception.ApiError;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApiScopesTest {

    @Test
    void every_controller_route_is_in_an_area_or_blocked() throws Exception {
        ClassPathScanningCandidateComponentProvider scan = new ClassPathScanningCandidateComponentProvider(false);
        scan.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        Set<String> unmapped = new TreeSet<>();
        int routes = 0;
        for (BeanDefinition bean : scan.findCandidateComponents("com.pointregister")) {
            Class<?> type = Class.forName(bean.getBeanClassName());
            RequestMapping base = AnnotatedElementUtils.findMergedAnnotation(type, RequestMapping.class);
            String[] prefixes = base == null || base.path().length == 0 ? new String[]{""} : base.path();
            for (Method m : type.getDeclaredMethods()) {
                RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(m, RequestMapping.class);
                if (mapping == null) continue;
                String[] paths = mapping.path().length == 0 ? new String[]{""} : mapping.path();
                for (String prefix : prefixes) {
                    for (String path : paths) {
                        String full = (prefix + (path.isEmpty() || path.startsWith("/") ? path : "/" + path));
                        String segment = ApiScopes.firstSegment(full);
                        routes++;
                        if (!ApiScopes.mapped(segment) && !ApiScopes.BLOCKED.contains(segment)) {
                            unmapped.add(segment + "  (" + type.getSimpleName() + " " + full + ")");
                        }
                    }
                }
            }
        }
        assertThat(routes).isGreaterThan(300);
        assertThat(unmapped).as("routes in no scope area and not blocked: add them to ApiScopes").isEmpty();
    }

    @Test
    void reads_need_read_and_everything_else_write() {
        assertThat(ApiScopes.need("GET", "/assets/123").scope()).isEqualTo("register:read");
        assertThat(ApiScopes.need("HEAD", "/assets").scope()).isEqualTo("register:read");
        assertThat(ApiScopes.need("POST", "/assets").scope()).isEqualTo("register:write");
        assertThat(ApiScopes.need("PATCH", "/work-orders/1").scope()).isEqualTo("maintenance:write");
        assertThat(ApiScopes.need("DELETE", "/fleet/drivers/1").scope()).isEqualTo("sectors:write");
        assertThat(ApiScopes.need("GET", "/audit-log").scope()).isEqualTo("audit:read");
        assertThat(ApiScopes.need("POST", "/branches").scope()).isEqualTo("organisation:write");
    }

    @Test
    void a_report_also_needs_read_on_what_it_reports_on() {
        assertThat(ApiScopes.need("GET", "/reports/finance/depreciation").scopes()).containsExactly("reports:read", "finance:read");
        assertThat(ApiScopes.need("GET", "/reports/maintenance/costs").scopes()).containsExactly("reports:read", "maintenance:read");
        assertThat(ApiScopes.need("GET", "/reports/movements").scopes()).containsExactly("reports:read", "movements:read");
        assertThat(ApiScopes.need("GET", "/reports/stocktake").scopes()).containsExactly("reports:read", "stocktake:read");
        assertThat(ApiScopes.need("GET", "/reports/register").scopes()).containsExactly("reports:read", "register:read");
        assertThat(ApiScopes.need("GET", "/reports/audit-pack").scopes())
                .containsExactly("reports:read", "register:read", "movements:read", "audit:read");
        ApiScopes.Need finance = ApiScopes.need("GET", "/reports/finance/depreciation");
        assertThat(finance.missing(List.of("reports:read"))).isEqualTo("finance:read");
        assertThat(finance.missing(List.of("reports:read", "finance:write"))).isNull();
    }

    @Test
    void people_settings_and_read_only_routes_are_blocked() {
        for (String path : List.of("/auth/login", "/me", "/me/mfa", "/invitations", "/billing", "/api-keys", "/api-keys/1/rotate",
                "/webhook-endpoints", "/support-grants", "/platform/organisations", "/devices", "/sync/pull", "/setup",
                "/saved-views", "/exports", "/exports/1/download-url", "/search", "/unknown-thing", "", "/")) {
            assertThat(ApiScopes.need("GET", path).blocked()).as(path).isTrue();
            assertThat(ApiScopes.need("GET", path).refusal()).isEqualTo(ApiScopes.ROUTE_BLOCKED);
        }
        // the organisation, members and roles are read only for keys
        assertThat(ApiScopes.need("GET", "/members").scope()).isEqualTo("organisation:read");
        assertThat(ApiScopes.need("PATCH", "/members/1").blocked()).isTrue();
        assertThat(ApiScopes.need("POST", "/organisation/sectors").blocked()).isTrue();
        assertThat(ApiScopes.need("POST", "/organisation/transfer-ownership").blocked()).isTrue();
        assertThat(ApiScopes.need("DELETE", "/audit-log").blocked()).isTrue();
    }

    @Test
    void the_developer_contract_is_open_to_every_key_for_reading_only() {
        for (String path : List.of("/developer/openapi.json", "/developer/webhook-events")) {
            ApiScopes.Need need = ApiScopes.need("GET", path);
            assertThat(need.blocked()).as(path).isFalse();
            assertThat(need.scope()).isNull();
            assertThat(need.missing(List.of())).isNull();
            assertThat(ApiScopes.need("POST", path).blocked()).isTrue();
        }
        // the rest of the developer area (share links) is not for keys
        assertThat(ApiScopes.need("GET", "/developer/share-links").blocked()).isTrue();
        assertThat(ApiScopes.need("POST", "/developer/share-links").blocked()).isTrue();
    }

    @Test
    void a_write_scope_includes_its_read() {
        assertThat(ApiScopes.allows(List.of("register:write"), "register:read")).isTrue();
        assertThat(ApiScopes.allows(List.of("register:read"), "register:write")).isFalse();
        assertThat(ApiScopes.allows(List.of("register:write"), "movements:read")).isFalse();
        assertThat(ApiScopes.allows(List.of("finance:read"), "finance:read")).isTrue();
    }

    @Test
    void scopes_are_checked_and_ordered() {
        assertThat(ApiScopes.normalise(List.of(" Reports:Read", "register:read", "register:write", "reports:read")))
                .containsExactly("register:write", "reports:read");
        assertThatThrownBy(() -> ApiScopes.normalise(List.of("register:admin"))).isInstanceOf(ApiError.class)
                .extracting("details").isEqualTo("SCOPE_INVALID");
        assertThatThrownBy(() -> ApiScopes.normalise(List.of("billing:read"))).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> ApiScopes.normalise(List.of("audit:write"))).isInstanceOf(ApiError.class);
        assertThatThrownBy(() -> ApiScopes.normalise(List.of())).isInstanceOf(ApiError.class)
                .extracting("details").isEqualTo("SCOPES_REQUIRED");
        assertThatThrownBy(() -> ApiScopes.normalise(null)).isInstanceOf(ApiError.class);
    }
}
