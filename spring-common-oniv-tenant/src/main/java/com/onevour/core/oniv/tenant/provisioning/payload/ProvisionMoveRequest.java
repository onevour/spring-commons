package com.onevour.core.oniv.tenant.provisioning.payload;

import java.util.Map;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/** body POST /tenants/{id}/move: database tujuan */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionMoveRequest {

    private Map<String, Object> database;
}
