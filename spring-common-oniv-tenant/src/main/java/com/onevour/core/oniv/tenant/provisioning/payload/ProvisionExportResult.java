package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/** jawaban POST / GET /tenants/{id}/exports/{export_id} */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionExportResult {

    /** menunggu giliran: satu ekspor berjalan per aplikasi, sisanya antre (tersimpan, tidak hilang saat restart) */
    public static final String QUEUED = "QUEUED";
    public static final String RUNNING = "RUNNING";
    public static final String READY = "READY";
    public static final String FAILED = "FAILED";

    private String exportId;
    /** QUEUED, RUNNING, READY (file bisa diunduh lewat GET .../file), FAILED (error; POST lagi = ulang) */
    private String status;
    private Long rows;
    private Integer tables;
    private Integer files;
    /** ukuran ZIP (byte) */
    private Long sizeBytes;
    private String error;
    private Long startedAt;
    private Long finishedAt;
    /** READY: jumlah part ZIP (GET .../file?part=n, n = 1..parts); null dari aplikasi lama = 1 */
    private Integer parts;
    /** FAILED: false = jangan dicoba lagi otomatis (terlalu besar, disk penuh, melewati batas waktu) */
    private Boolean retryable;

    /** error yang tidak sembuh dengan mencoba lagi otomatis */
    public static boolean retryable(String error) {
        if (error == null) return true;
        return !(error.startsWith("EXPORT_TOO_LARGE") || error.startsWith("EXPORT_NO_SPACE") || error.startsWith("EXPORT_TIMEOUT"));
    }
}
