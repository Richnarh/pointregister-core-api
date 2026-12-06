package com.pointregister.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;

import java.util.Arrays;
import java.util.List;

/**
 * Stateless security: every request is authenticated by {@link JwtAuthenticationFilter} (or is on a public route
 * from {@code public.routes}); permissions are checked with {@code @PreAuthorize}. CORS allows only the web app.
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {
    private final JwtAuthenticationFilter jwtAuthenticationFilter;

    public SecurityConfig(JwtAuthenticationFilter jwtAuthenticationFilter) {
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
    }

    /** A path the firewall refuses (e.g. "/a/../b", encoded dots) is a 400, not a server error. */
    @Bean
    public org.springframework.security.web.firewall.RequestRejectedHandler requestRejectedHandler() {
        return new org.springframework.security.web.firewall.HttpStatusRequestRejectedHandler();
    }

    /**
     * The JWT filter runs inside the security chain only. Registered as a plain servlet filter too, it would run
     * first and the chain would then reset the security context.
     */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<JwtAuthenticationFilter> jwtFilterRegistration(
            JwtAuthenticationFilter filter) {
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    /** Idempotency keys, after the security filters (they need the signed-in context). */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<IdempotencyFilter> idempotencyFilter(IdempotencyStore store) {
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(new IdempotencyFilter(store));
        registration.setOrder(org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties.DEFAULT_FILTER_ORDER + 10);
        return registration;
    }

    /** The mobile app's X-App-Version (426 below the minimum) and X-Device-Id (401 once revoked), after the security filters. */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<DeviceFilter> deviceFilter(
            com.pointregister.sync.application.DeviceService devices, com.pointregister.sync.application.AppVersionPolicy versions) {
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(new DeviceFilter(devices, versions));
        registration.setOrder(org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties.DEFAULT_FILTER_ORDER + 4);
        return registration;
    }

    /** Every request of a support session, written to the organisation's audit log (after the security filters). */
    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<SupportAudit> supportAuditFilter(
            com.pointregister.factory.CrudService cs, org.springframework.transaction.PlatformTransactionManager tm) {
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(new SupportAudit(cs, tm));
        registration.setOrder(org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterProperties.DEFAULT_FILTER_ORDER + 5);
        return registration;
    }

    /** No form or basic login: stops Boot from generating a default user and password. */
    @Bean
    public UserDetailsService userDetailsService() {
        return new InMemoryUserDetailsManager();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, @Value("${client.url}") String clientUrl) throws Exception {
        CorsConfiguration cors = new CorsConfiguration();
        // client.url may be a comma-separated list
        cors.setAllowedOrigins(Arrays.stream(clientUrl.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList());
        cors.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS", "PATCH"));
        cors.setAllowedHeaders(List.of("Authorization", "Content-Type", "X-Requested-With", "Idempotency-Key", "X-Request-Id",
                "X-Device-Id", "X-App-Version"));
        cors.setExposedHeaders(List.of("Idempotency-Replayed", "Retry-After", "X-Request-Id", "Content-Disposition",
                "X-Label-Count", "X-Page-Count", "X-Result-Truncated"));
        cors.setAllowCredentials(true);
        cors.setMaxAge(3600L);

        CorsConfigurationSource corsSource = request -> cors;
        http.cors(c -> c.configurationSource(corsSource))
                // the refresh cookie is SameSite=Strict and refresh also requires X-Requested-With
                .csrf(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // the JWT filter writes its own 401/403; everything that reaches the controllers is authorised there
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .addFilterBefore(jwtAuthenticationFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
