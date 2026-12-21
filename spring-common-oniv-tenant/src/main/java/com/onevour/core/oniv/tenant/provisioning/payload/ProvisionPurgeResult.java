package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

import java.util.LinkedHashMap;
import java.util.Map;

/** hasil purge: PURGED, atau ALREADY_PURGED bila tenant / databasenya sudah tidak ada (job diulang) */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionPurgeResult {

    public static final String PURGED = "PURGED";
    public static final String ALREADY_PURGED = "ALREADY_PURGED";
    public static final String DELETE_ROWS = "DELETE_ROWS";
    public static final String DROP_DATABASE = "DROP_DATABASE";

    private String tenantKey;
    private String status;
    /** DELETE_ROWS (database bersama) atau DROP_DATABASE (database khusus tenant, setelah barisnya dihapus) */
    private String mode;
    /** baris terhapus per tabel, urut hapus */
    private Map<String, Long> tables = new LinkedHashMap<>();
    private long rows;
    private long durationMs;
    /** file di luar database yang dimasukkan ke antrean hapus purge ini (dihapus worker, async) */
    private int filesQueued;
    /** file tenant yang belum selesai dihapus worker saat jawaban dibuat */
    private long filesPending;
}
