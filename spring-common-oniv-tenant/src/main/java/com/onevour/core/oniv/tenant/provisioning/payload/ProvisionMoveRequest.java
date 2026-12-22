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

    /**
     * true = pindah online (2.6.0): tenant tetap ACTIVE selama salin, registry belum MOVING; oniv memanggil
     * POST move/cutover setelah status READY. null / false = pindah biasa (registry MOVING dulu)
     */
    private Boolean online;

    /**
     * 2.6.1, opsional: true = semua koneksi pindah ke server asal dan tujuan wajib TLS dengan sertifikat diverifikasi
     * (oniv mengirim true untuk pindah lintas data center). Server tanpa TLS / verifikasi gagal = pindah gagal
     * MOVE_TLS_REQUIRED / MOVE_TLS_FAILED, tidak pernah plaintext. null / false = koneksi seperti 2.6.0
     */
    private Boolean tlsRequired;

    public boolean isTlsRequiredMove() {
        return Boolean.TRUE.equals(tlsRequired);
    }

    public boolean isOnlineMove() {
        return Boolean.TRUE.equals(online);
    }
}
