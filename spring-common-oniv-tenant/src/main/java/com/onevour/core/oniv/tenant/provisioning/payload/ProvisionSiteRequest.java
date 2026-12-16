package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/** body tambah / ubah site */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionSiteRequest {

    private String tenantId;
    private String siteCode;
    private String name;
    private String siteName;
    private String businessType;
    private String timeZone;
    private String address;
    private String npwp;
    private String phone;
}
