package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/**
 * body PUT /tenants/{id}/users/{accountId} (UPDATE_USER): admin mengubah {@code externalId} / nama akun.
 * {@code login} hanya informasi (kunci login tidak berubah).
 */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionUpdateUserRequest {

    private String tenantId;
    private String accountId;
    private String login;
    private String externalId;
    private String name;
}
