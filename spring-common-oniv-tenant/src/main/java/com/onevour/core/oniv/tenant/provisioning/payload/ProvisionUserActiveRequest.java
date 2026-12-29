package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/** body opsional POST /tenants/{id}/users/{accountId}/deactivate dan /activate; oniv lama tidak mengirimnya */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionUserActiveRequest {

    /** site_id balikan addSite / seed; null = berlaku di seluruh tenant */
    private String siteId;
}
