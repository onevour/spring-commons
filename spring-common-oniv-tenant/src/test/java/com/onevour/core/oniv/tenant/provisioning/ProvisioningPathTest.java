package com.onevour.core.oniv.tenant.provisioning;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ProvisioningPathTest {

    @Test
    void shouldGiveSameUrlForBothAllowedContextPaths() {
        assertThat("" + ProvisioningPath.mappingFor("")).isEqualTo("/api/internal/provisioning");
        assertThat("/api" + ProvisioningPath.mappingFor("/api/")).isEqualTo("/api/internal/provisioning");
        assertThat(ProvisioningPath.mappingFor(null)).isEqualTo("/api/internal/provisioning");
    }

    @Test
    void shouldRefuseOtherContextPath() {
        assertThat(ProvisioningPath.mappingFor("/csa")).isNull();
    }
}
