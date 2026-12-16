package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/** body suspend tenant / site */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionSuspendRequest {

    private String reason;
    /** SUSPENDED (default) atau READ_ONLY */
    private String mode;
}
