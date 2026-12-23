package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/** body POST /tenants/{id}/exports: ekspor data tenant untuk pelanggan (job EXPORT oniv-account) */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionExportRequest {

    /** id ekspor dari oniv; sama setiap ulang (idempoten), huruf / angka / '-' saja */
    private String exportId;
    /** tenant_id oniv (ULID) pemilik tenant ini di registry, sebagai pengaman */
    private String onivTenantId;
    /** batas total ekspor (byte) dari paket di oniv; null = baku aplikasi (onevour.tenant.export.max-bytes), 0 = tanpa batas */
    private Long maxBytes;
    /** ukuran satu part ZIP (byte) dari paket di oniv; null = baku aplikasi (onevour.tenant.export.part-bytes) */
    private Long partBytes;
}
