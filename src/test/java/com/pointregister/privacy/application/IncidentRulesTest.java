package com.pointregister.privacy.application;

import org.junit.jupiter.api.Test;

import static com.pointregister.privacy.application.DataRequestRulesTest.assertCode;
import static org.assertj.core.api.Assertions.assertThat;

class IncidentRulesTest {
    @Test
    void anIncidentMovesForwardOnly() {
        assertThat(IncidentRules.status(null, "OPEN")).isEqualTo("OPEN");
        assertThat(IncidentRules.status("contained", "OPEN")).isEqualTo("CONTAINED");
        assertCode(() -> IncidentRules.status("OPEN", "CONTAINED"), "STATUS_INVALID");
        assertCode(() -> IncidentRules.status("GONE", "OPEN"), "STATUS_INVALID");
    }

    @Test
    void noticesGoToAKnownAudience() {
        assertThat(IncidentRules.audience("dpc")).isEqualTo("DPC");
        assertCode(() -> IncidentRules.audience("press"), "AUDIENCE_INVALID");
        assertThat(IncidentRules.recipient("CUSTOMER", "x@example.com")).isNull();
        assertThat(IncidentRules.recipient("DPC", null)).isNull();
        assertThat(IncidentRules.recipient("INDIVIDUAL", " ama@example.com ")).isEqualTo("ama@example.com");
        assertCode(() -> IncidentRules.recipient("INDIVIDUAL", null), "RECIPIENT_INVALID");
        assertCode(() -> IncidentRules.recipient("DPC", "not an email"), "RECIPIENT_INVALID");
    }

    @Test
    void eachAudienceHasATemplate() {
        assertThat(IncidentRules.TEMPLATES).extracting(PlatformPrivacyService.NoticeTemplate::audience)
                .containsExactly("DPC", "CUSTOMER", "INDIVIDUAL");
        assertCode(() -> IncidentRules.title(" "), "TITLE_INVALID");
        assertCode(() -> IncidentRules.people(-1), "PEOPLE_AFFECTED_INVALID");
    }
}
