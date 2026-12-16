package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/** balikan GET /tenants/{id}: database yang dipakai tenant dan status pindahnya */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class TenantStatusResult {

    private String tenantKey;
    private String status;
    /** key node database (seperti dikirim oniv saat pindah DB) */
    private String dbKey;
    private String databaseName;
    /** MOVING / DONE / FAILED; null = belum pernah dipindah */
    private String moveStatus;
    private String moveError;
}
