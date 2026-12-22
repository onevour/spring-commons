package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/**
 * body POST /tenants/{id}/users/{previousAccountId}/move (MOVE_USER): akun MANAGED pindah site = akun baru di oniv.
 * Aplikasi menautkan user / karyawan lama ke {@code accountId} baru; idempoten terhadap
 * ({@code previousAccountId}, {@code accountId}).
 */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionMoveUserRequest {

    private String tenantId;
    private String siteId;
    private String siteCode;
    private String previousAccountId;
    private String previousLogin;
    private String accountId;
    private String login;
    private String externalId;
    private String name;
    private String accountType;
}
