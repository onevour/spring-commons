package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/** balikan POST /tenants; external_id diisi library (tenant key registry) */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionTenantResult {

    private String externalId;
    private String loginUrl;
    private String adminUsername;
    private String branchUid;
    private String siteId;
}
