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
     * ambil ekspor untuk {@code runner}: baru, gagal sebelumnya, atau berjalan dengan heartbeat basi.
     *
     * @return false = sedang dijalankan pelari lain yang masih hidup, atau sudah READY
     */
    public boolean claim(String exportId, String tenantKey, String onivTenantId, String runner, long now) {
        Optional<Export> current = find(exportId);
        if (!current.isPresent()) {
            try {
                jdbc.update("INSERT INTO " + TABLE + " (export_id, tenant_key, oniv_tenant_id, status, runner, started_at, heartbeat) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)", exportId, tenantKey, onivTenantId, ProvisionExportResult.RUNNING, runner, now, now);
                return true;
            } catch (DuplicateKeyException e) {
                return false;
            }
        }
        Export old = current.get();
        if (ProvisionExportResult.READY.equals(old.status)) return false;
        if (ProvisionExportResult.RUNNING.equals(old.status) && old.heartbeat >= now - STALE.toMillis()) return false;
        return jdbc.update("UPDATE " + TABLE + " SET status = ?, error = NULL, runner = ?, started_at = ?, heartbeat = ?, finished_at = NULL "
                        + "WHERE export_id = ? AND heartbeat = ? AND status = ?", ProvisionExportResult.RUNNING, runner, now, now, exportId,
                old.heartbeat, old.status) == 1;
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
