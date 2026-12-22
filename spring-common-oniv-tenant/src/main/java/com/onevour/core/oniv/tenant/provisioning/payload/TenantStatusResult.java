package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.annotation.JsonInclude;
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
    /**
     * MOVING / DONE / FAILED; pindah online juga SYNCING (tenant ACTIVE, salin berjalan) dan READY (siap cutover:
     * oniv mencatat MOVING lalu memanggil POST move/cutover). null = belum pernah dipindah
     */
    private String moveStatus;
    private String moveError;
    /** angka progres pindah online; null untuk pindah biasa */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private MoveProgress moveProgress;

    @Data
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class MoveProgress {
        /** tahap library: SYNCING, CUTOVER, SWITCHING, CLEANING, DONE, FAILED */
        private String stage;
        private long rowsCopied;
        private int tablesDone;
        private int tablesTotal;
        /** salin keyset semua tabel selesai */
        private boolean synced;
        /** perubahan di asal yang belum sampai di tujuan */
        private long pendingChanges;
        /** putaran kejar perubahan */
        private long round;
        /** epoch ms pindah dimulai */
        private long startedAt;
        /** tabel yang disalin utuh saat cutover (tanpa primary key, newIds, syarat tenant bukan kolom langsung) */
        private int fullCopyTables;
        private long fullCopyRows;
        /** perkiraan lama salin utuh saat cutover (detik), dari onevour.tenant.move.full-copy-rows-per-second */
        private long cutoverEstimateSeconds;
    }
}
