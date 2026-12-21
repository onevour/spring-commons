package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ProvisionSiteRequestTest {

    final ObjectMapper mapper = new ObjectMapper();

    @Test
    void shouldKeepUnknownFieldsAsExtras() throws Exception {
        // Arrange: ADD_SITE ERP membawa profil usaha site
        String json = "{\"tenant_id\":\"T1\",\"site_code\":\"S002\",\"business_type\":\"SERVICES\","
                + "\"business_industry\":\"AUTOMOTIVE\",\"data_start_date\":\"2026-12-01\"}";

        // Act
        ProvisionSiteRequest request = mapper.readValue(json, ProvisionSiteRequest.class);

        // Assert
        assertThat(request.getBusinessType()).isEqualTo("SERVICES");
        assertThat(request.getExtras()).containsEntry("business_industry", "AUTOMOTIVE").containsEntry("data_start_date", "2026-12-01");
    }

    @Test
    void shouldGiveEmptyExtrasForOldCallers() throws Exception {
        // Arrange: pemanggil lama tanpa field tambahan
        String json = "{\"tenant_id\":\"T1\",\"site_code\":\"S002\",\"site_name\":\"Cabang\"}";

        // Act
        ProvisionSiteRequest request = mapper.readValue(json, ProvisionSiteRequest.class);

        // Assert
        assertThat(request.getExtras()).isEmpty();
        assertThat(mapper.writeValueAsString(request)).doesNotContain("extras");
    }
}
