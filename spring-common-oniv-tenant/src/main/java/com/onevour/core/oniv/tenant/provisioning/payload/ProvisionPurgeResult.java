package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * hasil / status purge: PURGING (job berjalan di aplikasi, oniv poll ulang), PURGED, ALREADY_PURGED bila tenant /
 * databasenya sudah tidak ada (job diulang), atau FAILED (dengan error; POST lagi = lanjut dari tabel yang belum selesai)
 */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionPurgeResult {

    public static final String PURGED = "PURGED";
    public static final String ALREADY_PURGED = "ALREADY_PURGED";
    public static final String PURGING = "PURGING";
    public static final String FAILED = "FAILED";
    public static final String DELETE_ROWS = "DELETE_ROWS";
    public static final String DROP_DATABASE = "DROP_DATABASE";

    private String tenantKey;
    private String status;
    /** tahap job: QUEUED, FILES, ARCHIVING, DELETING, DROPPING, DONE */
    private String stage;
    /** DELETE_ROWS (database bersama, bertahap per batch) atau DROP_DATABASE (database khusus tenant, langsung dihapus) */
    private String mode;
    /** baris terhapus per tabel, urut hapus */
    private Map<String, Long> tables = new LinkedHashMap<>();
    private long rows;
    private long durationMs;
    /** file di luar database yang dimasukkan ke antrean hapus purge ini (dihapus worker, async) */
    private int filesQueued;
    /** file tenant yang belum selesai dihapus worker saat jawaban dibuat */
    private long filesPending;
    /** arsip sebelum hapus (prod); null = tanpa arsip */
    private String archiveId;
    /** tanggal arsip kedaluwarsa dan dihapus (ISO, UTC) */
    private String archiveExpiresAt;
    private String error;
    private Long startedAt;
    private Long finishedAt;
}
