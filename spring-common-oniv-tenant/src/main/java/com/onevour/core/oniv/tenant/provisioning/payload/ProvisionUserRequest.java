package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/**
 * body POST /tenants/{id}/users (CREATE_USER). {@code login} MANAGED = {@code cid:sid:nama} huruf kecil, maks 128,
 * dipakai apa adanya sebagai kunci. {@code externalId}, {@code previousAccountId}, {@code previousLogin} (2.6.0)
 * opsional: oniv lama tidak mengirimnya.
 */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionUserRequest {

    private String tenantId;
    private String accountId;
    private String siteId;
    private String name;
    private String login;
    private String email;
    private String accountType;

    /** kode bisnis cabang (salesman_id / driver_id / kode karyawan), huruf asli, unik per site; null = tidak ada */
    private String externalId;

    /** akun MANAGED lama sebelum pindah site (fallback MOVE_USER): tautkan data lama ke user baru */
    private String previousAccountId;

    private String previousLogin;
}
