package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/**
 * body POST /tenants/{id}/head-office: kantor pusat (HO) company produk pindah dari site {@code from} ke site
 * {@code to}. Dipanggil oniv-account di langkah APP_PREPARE job MOVE_HEAD_OFFICE, saat company produk READ_ONLY dan
 * sebelum oniv memindah pemilik company produk. Batal = dipanggil lagi dengan arah terbalik.
 */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionHeadOfficeRequest {

    /** id pindah HO dari oniv; sama setiap ulang (idempoten) */
    private String moveId;
    /** tenant_id oniv (ULID) site HO lama: pemilik company produk saat ini di registry */
    private String fromTenantId;
    /** tenant_id oniv (ULID) site HO baru */
    private String toTenantId;
    /** id site aplikasi HO lama (external_site_id oniv) */
    private String fromSiteId;
    /** id site aplikasi HO baru (external_site_id oniv) */
    private String toSiteId;
    private String reason;
}
