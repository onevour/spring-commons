package com.onevour.core.oniv.tenant.provisioning.payload;

import java.util.Set;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/** body PUT /tenants/{id}/modules */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionModulesRequest {

    private Set<String> modules;
}
