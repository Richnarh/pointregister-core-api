package com.pointregister.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LegalGateExemptionTest {
    @Test
    void onlyTheLegalAcceptanceRoutesStayOpen() {
        assertThat(JwtAuthenticationFilter.legalExempt("/me/legal")).isTrue();
        assertThat(JwtAuthenticationFilter.legalExempt("/me/legal/accept")).isTrue();
        assertThat(JwtAuthenticationFilter.legalExempt("/me/legally")).isFalse();
        assertThat(JwtAuthenticationFilter.legalExempt("/me")).isFalse();
        assertThat(JwtAuthenticationFilter.legalExempt("/assets")).isFalse();
    }
}
