package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/** hapus permanen tenant yang dicabut; ULID oniv sebagai pengaman: harus sama dengan oniv_tenant_id tenant di registry */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionPurgeRequest {

    private String onivTenantId;
    private String reason;
}
