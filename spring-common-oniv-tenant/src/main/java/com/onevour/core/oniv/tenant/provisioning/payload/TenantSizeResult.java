package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * ukuran data tenant: DATABASE (database khusus tenant, ukuran pasti) atau ESTIMATE (database bersama: baris tenant x
 * rata-rata byte per baris tabel dari statistik engine)
 */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class TenantSizeResult {

    public static final String DATABASE = "DATABASE";
    public static final String ESTIMATE = "ESTIMATE";

    private String tenantKey;
    private String method;
    private String tier;
    private long bytes;
    private long rows;
    private String largestTable;
    private long largestTableRows;
    private Map<String, Table> tables = new LinkedHashMap<>();
    private String measuredAt;
    private long durationMs;

    @Data
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class Table {
        private long rows;
        private long bytes;
    }
}
