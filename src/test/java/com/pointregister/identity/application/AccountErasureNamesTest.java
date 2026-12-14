package com.pointregister.identity.application;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class AccountErasureNamesTest {
    @Test
    void anErasedPersonShowsAsAFormerMemberWithAShortId() {
        UUID id = UUID.fromString("0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b");
        assertThat(AccountErasure.formerName(id)).isEqualTo("Former member 2E3F4A5B");
        assertThat(AccountErasure.alias(id)).isEqualTo("former-member:2E3F4A5B");
    }
}
