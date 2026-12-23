package com.onevour.core.oniv.tenant.export;

import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionExportResult;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * Catatan ekspor di database utama aplikasi, dibuat library (DDL sama PostgreSQL / MariaDB): satu baris per export_id.
 * Satu pelari per ekspor di banyak instance: {@link #claim} hanya berhasil untuk ekspor baru, gagal, atau berjalan dengan
 * heartbeat lebih tua dari {@link #STALE} (instance mati).
 */
public class ExportStore {

    public static final String TABLE = "oniv_tenant_export";

    public static final Duration STALE = Duration.ofMinutes(10);

    static final String DDL = "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
            + "export_id VARCHAR(64) NOT NULL PRIMARY KEY, tenant_key VARCHAR(128) NOT NULL, oniv_tenant_id VARCHAR(64), "
            + "status VARCHAR(16) NOT NULL, storage_key VARCHAR(500), rows_total BIGINT, tables_total INT, files_total INT, "
            + "size_bytes BIGINT, error VARCHAR(1000), runner VARCHAR(64), started_at BIGINT NOT NULL, heartbeat BIGINT NOT NULL, "
            + "finished_at BIGINT)";

    private static final String COLUMNS = "export_id, tenant_key, oniv_tenant_id, status, storage_key, rows_total, tables_total, files_total, "
            + "size_bytes, error, runner, started_at, heartbeat, finished_at";

    private static final RowMapper<Export> ROW = (rs, i) -> {
        Export e = new Export();
        e.exportId = rs.getString("export_id");
        e.tenantKey = rs.getString("tenant_key");
        e.onivTenantId = rs.getString("oniv_tenant_id");
        e.status = rs.getString("status");
        e.storageKey = rs.getString("storage_key");
        long rows = rs.getLong("rows_total");
        e.rows = rs.wasNull() ? null : rows;
        int tables = rs.getInt("tables_total");
        e.tables = rs.wasNull() ? null : tables;
        int files = rs.getInt("files_total");
        e.files = rs.wasNull() ? null : files;
        long size = rs.getLong("size_bytes");
        e.sizeBytes = rs.wasNull() ? null : size;
        e.error = rs.getString("error");
        e.runner = rs.getString("runner");
        e.startedAt = rs.getLong("started_at");
        e.heartbeat = rs.getLong("heartbeat");
        long finished = rs.getLong("finished_at");
        e.finishedAt = rs.wasNull() ? null : finished;
        return e;
    };

    private final JdbcTemplate jdbc;

    public ExportStore(DataSource mainDataSource) {
        this.jdbc = new JdbcTemplate(mainDataSource);
        jdbc.execute(DDL);
    }

    public Optional<Export> find(String exportId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE export_id = ?", ROW, exportId).stream().findFirst();
    }

    public List<Export> byTenant(String tenantKey) {
        return jdbc.query("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE tenant_key = ?", ROW, tenantKey);
    }

    /**
     * catat permintaan ekspor: baru = QUEUED, FAILED = QUEUED lagi (ulang). Yang QUEUED / RUNNING / READY dibiarkan
     * (idempoten).
     */
    public void enqueue(String exportId, String tenantKey, String onivTenantId, long now) {
        Optional<Export> current = find(exportId);
        if (!current.isPresent()) {
            try {
                jdbc.update("INSERT INTO " + TABLE + " (export_id, tenant_key, oniv_tenant_id, status, started_at, heartbeat) "
                        + "VALUES (?, ?, ?, ?, ?, ?)", exportId, tenantKey, onivTenantId, ProvisionExportResult.QUEUED, now, now);
            } catch (DuplicateKeyException e) {
                // ** dua permintaan bersamaan: yang lain sudah mencatat
            }
            return;
        }
        if (ProvisionExportResult.FAILED.equals(current.get().status)) {
            jdbc.update("UPDATE " + TABLE + " SET status = ?, error = NULL, runner = NULL, started_at = ?, heartbeat = ?, finished_at = NULL "
                    + "WHERE export_id = ? AND status = ?", ProvisionExportResult.QUEUED, now, now, exportId, ProvisionExportResult.FAILED);
        }
    }

    /**
     * ambil antrean berikutnya untuk {@code runner} bila tidak ada ekspor lain yang berjalan (heartbeat segar) di
     * aplikasi ini: QUEUED tertua, atau RUNNING yang pelarinya mati (heartbeat lebih tua dari {@link #STALE}).
     */
    public Optional<Export> claimNext(String runner, long now) {
        long stale = now - STALE.toMillis();
        Integer running = jdbc.queryForObject("SELECT COUNT(*) FROM " + TABLE + " WHERE status = ? AND heartbeat >= ?", Integer.class,
                ProvisionExportResult.RUNNING, stale);
        if (running != null && running > 0) return Optional.empty();
        List<Export> next = jdbc.query("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE status = ? OR (status = ? AND heartbeat < ?) "
                + "ORDER BY started_at, export_id LIMIT 1", ROW, ProvisionExportResult.QUEUED, ProvisionExportResult.RUNNING, stale);
        if (next.isEmpty()) return Optional.empty();
        Export candidate = next.get(0);
        int claimed = jdbc.update("UPDATE " + TABLE + " SET status = ?, error = NULL, runner = ?, heartbeat = ?, finished_at = NULL "
                        + "WHERE export_id = ? AND status = ? AND heartbeat = ?", ProvisionExportResult.RUNNING, runner, now,
                candidate.exportId, candidate.status, candidate.heartbeat);
        if (claimed != 1) return Optional.empty();
        // ** dua instance bisa mengambil bersamaan: yang bukan pertama (started_at, export_id) mengembalikan miliknya ke antrean
        List<String> runners = jdbc.queryForList("SELECT export_id FROM " + TABLE + " WHERE status = ? AND heartbeat >= ? "
                + "ORDER BY started_at, export_id", String.class, ProvisionExportResult.RUNNING, stale);
        if (runners.size() > 1 && !candidate.exportId.equals(runners.get(0))) {
            jdbc.update("UPDATE " + TABLE + " SET status = ?, runner = NULL WHERE export_id = ? AND runner = ?", ProvisionExportResult.QUEUED,
                    candidate.exportId, runner);
            return Optional.empty();
        }
        return find(candidate.exportId);
    }

    public boolean heartbeat(String exportId, String runner, long now) {
        return jdbc.update("UPDATE " + TABLE + " SET heartbeat = ? WHERE export_id = ? AND runner = ? AND status = ?",
                now, exportId, runner, ProvisionExportResult.RUNNING) == 1;
    }

    public void ready(String exportId, String storageKey, TenantExporter.Result result, long now) {
        jdbc.update("UPDATE " + TABLE + " SET status = ?, storage_key = ?, rows_total = ?, tables_total = ?, files_total = ?, size_bytes = ?, "
                        + "heartbeat = ?, finished_at = ? WHERE export_id = ?", ProvisionExportResult.READY, storageKey, result.getRows(),
                result.getTables(), result.getFiles(), result.getBytes(), now, now, exportId);
    }

    public void failed(String exportId, String error, long now) {
        jdbc.update("UPDATE " + TABLE + " SET status = ?, error = ?, heartbeat = ?, finished_at = ? WHERE export_id = ?",
                ProvisionExportResult.FAILED, error == null ? null : error.substring(0, Math.min(1000, error.length())), now, now, exportId);
    }

    public void delete(String exportId) {
        jdbc.update("DELETE FROM " + TABLE + " WHERE export_id = ?", exportId);
    }

    public void deleteByTenant(String tenantKey) {
        jdbc.update("DELETE FROM " + TABLE + " WHERE tenant_key = ?", tenantKey);
    }

    /** satu baris ekspor */
    public static final class Export {
        private String exportId;
        private String tenantKey;
        private String onivTenantId;
        private String status;
        private String storageKey;
        private Long rows;
        private Integer tables;
        private Integer files;
        private Long sizeBytes;
        private String error;
        private String runner;
        private long startedAt;
        private long heartbeat;
        private Long finishedAt;

        public String getExportId() {
            return exportId;
        }

        public String getTenantKey() {
            return tenantKey;
        }

        public String getOnivTenantId() {
            return onivTenantId;
        }

        public String getStatus() {
            return status;
        }

        public String getStorageKey() {
            return storageKey;
        }

        public ProvisionExportResult result() {
            ProvisionExportResult r = new ProvisionExportResult();
            r.setExportId(exportId);
            r.setStatus(status);
            r.setRows(rows);
            r.setTables(tables);
            r.setFiles(files);
            r.setSizeBytes(sizeBytes);
            r.setError(error);
            r.setStartedAt(startedAt);
            r.setFinishedAt(finishedAt);
            return r;
        }
    }
}
