package com.pointregister.organisation.application;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class VerificationDocumentKindsTest {
    @Test
    void verificationAsksForBusinessDocumentsOnlyNeverPersonalId() {
        assertThat(OrganisationFilesService.DOCUMENT_KINDS)
                .containsExactlyInAnyOrder("REGISTRATION_CERTIFICATE", "TIN_CERTIFICATE", "OPERATING_LICENCE", "OTHER")
                .doesNotContain("OWNER_ID");
    }
}
