package com.onevour.core.oniv.tenant.provisioning;

import lombok.Data;

/** satu job purge tenant (baris {@value PurgeStore#TABLE}) */
@Data
public class PurgeJob {

    public static final String PURGING = "PURGING";
    public static final String PURGED = "PURGED";
    public static final String FAILED = "FAILED";

    public static final String STAGE_QUEUED = "QUEUED";
    public static final String STAGE_FILES = "FILES";
    public static final String STAGE_ARCHIVING = "ARCHIVING";
    public static final String STAGE_DELETING = "DELETING";
    public static final String STAGE_DROPPING = "DROPPING";
    public static final String STAGE_DONE = "DONE";

    private String tenantKey;
    private String onivTenantId;
    private String status;
    private String stage;
    private String mode;
    /** tanggal hapus pencabutan yang dijalankan job ini (registry removal.purge_after) */
    private String purgeAfter;
    private String reason;
    private int filesQueued;
    private String archiveId;
    /** kode HTTP kegagalan (mis. 501 file tanpa TenantFileStore); null = 500 */
    private Integer errorCode;
    private String error;
    /** instance yang menjalankan */
    private String owner;
    private long startedAt;
    private long heartbeat;
    private Long finishedAt;
}
