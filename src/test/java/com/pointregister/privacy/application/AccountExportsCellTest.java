package com.pointregister.privacy.application;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AccountExportsCellTest {
    @Test
    void cellsAreQuotedAndNeverFormulas() {
        assertThat(AccountExports.cell("Accra")).isEqualTo("Accra");
        assertThat(AccountExports.cell("=HYPERLINK(\"x\")")).isEqualTo("\"'=HYPERLINK(\"\"x\"\")\"");
        assertThat(AccountExports.cell("-1")).isEqualTo("'-1");
        assertThat(AccountExports.cell("a,b")).isEqualTo("\"a,b\"");
        assertThat(AccountExports.cell("")).isEmpty();
    }
}
