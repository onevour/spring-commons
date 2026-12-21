package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.move.DeleteProgress;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Catatan job purge di database utama aplikasi, dibuat library (DDL sama PostgreSQL / MariaDB):
 * <ul>
 * <li>{@value #TABLE}: satu baris per tenant key: status, tahap, pemilik (instance yang menjalankan) dan heartbeat;</li>
 * <li>{@value #TABLES}: progres per tabel, supaya purge yang terputus lanjut dari tabel yang belum selesai.</li>
 * </ul>
 * Satu pelari per tenant di banyak instance: {@link #claim} hanya berhasil bila belum ada job berjalan, atau heartbeat
 * job itu lebih tua dari {@link #STALE} (instance mati).
 */
public class PurgeStore {

    public static final String TABLE = "oniv_tenant_purge";
    public static final String TABLES = "oniv_tenant_purge_table";

    /** heartbeat lebih tua dari ini = pelari dianggap mati, job boleh diambil instance lain */
    public static final Duration STALE = Duration.ofMinutes(10);

    static final String DDL = "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
            + "tenant_key VARCHAR(128) NOT NULL PRIMARY KEY, oniv_tenant_id VARCHAR(64) NOT NULL, status VARCHAR(16) NOT NULL, "
            + "stage VARCHAR(16) NOT NULL, purge_mode VARCHAR(16), purge_after VARCHAR(10), reason VARCHAR(500), "
            + "files_queued INT NOT NULL DEFAULT 0, archive_id VARCHAR(128), error_code INT, error VARCHAR(1000), "
            + "runner VARCHAR(64), started_at BIGINT NOT NULL, heartbeat BIGINT NOT NULL, finished_at BIGINT)";

    static final String TABLES_DDL = "CREATE TABLE IF NOT EXISTS " + TABLES + " ("
            + "tenant_key VARCHAR(128) NOT NULL, table_name VARCHAR(64) NOT NULL, ordinal_no INT NOT NULL, "
            + "rows_deleted BIGINT NOT NULL DEFAULT 0, done SMALLINT NOT NULL DEFAULT 0, PRIMARY KEY (tenant_key, table_name))";

    private static final String COLUMNS = "tenant_key, oniv_tenant_id, status, stage, purge_mode, purge_after, reason, files_queued, "
            + "archive_id, error_code, error, runner, started_at, heartbeat, finished_at";

    private static final RowMapper<PurgeJob> ROW = (rs, i) -> {
        PurgeJob job = new PurgeJob();
        job.setTenantKey(rs.getString("tenant_key"));
        job.setOnivTenantId(rs.getString("oniv_tenant_id"));
        job.setStatus(rs.getString("status"));
        job.setStage(rs.getString("stage"));
        job.setMode(rs.getString("purge_mode"));
        job.setPurgeAfter(rs.getString("purge_after"));
        job.setReason(rs.getString("reason"));
        job.setFilesQueued(rs.getInt("files_queued"));
        job.setArchiveId(rs.getString("archive_id"));
        int code = rs.getInt("error_code");
        job.setErrorCode(rs.wasNull() ? null : code);
        job.setError(rs.getString("error"));
        job.setOwner(rs.getString("runner"));
        job.setStartedAt(rs.getLong("started_at"));
        job.setHeartbeat(rs.getLong("heartbeat"));
        long finished = rs.getLong("finished_at");
        job.setFinishedAt(rs.wasNull() ? null : finished);
        return job;
    };

    private final JdbcTemplate jdbc;

    public PurgeStore(DataSource mainDataSource) {
        this.jdbc = new JdbcTemplate(mainDataSource);
        jdbc.execute(DDL);
        jdbc.execute(TABLES_DDL);
    }

    public Optional<PurgeJob> find(String tenantKey) {
        return jdbc.query("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE tenant_key = ?", ROW, tenantKey).stream().findFirst();
    }

    /**
     * ambil job purge tenant untuk {@code owner}: baru, gagal sebelumnya (lanjut dari progres tabel), selesai untuk
     * pencabutan lain (purge_after berbeda = progres lama dibuang), atau berjalan dengan heartbeat basi.
     *
     * @return false = job sedang dijalankan pelari lain yang masih hidup, atau sudah selesai untuk pencabutan ini
     */
    public boolean claim(PurgeJob job, long now) {
        Optional<PurgeJob> current = find(job.getTenantKey());
        if (!current.isPresent()) {
            try {
                insert(job, now);
                return true;
            } catch (DuplicateKeyException e) {
                return false;
            }
        }
        PurgeJob old = current.get();
        boolean sameRemoval = job.getPurgeAfter() != null && job.getPurgeAfter().equals(old.getPurgeAfter());
        if (PurgeJob.PURGED.equals(old.getStatus()) && sameRemoval) return false;
        if (!sameRemoval) jdbc.update("DELETE FROM " + TABLES + " WHERE tenant_key = ?", job.getTenantKey());
        // ** bersyarat: dua instance yang mengklaim bersamaan, hanya satu yang mengubah baris
        int updated = jdbc.update("UPDATE " + TABLE + " SET oniv_tenant_id = ?, status = ?, stage = ?, purge_mode = NULL, purge_after = ?, "
                        + "reason = ?, files_queued = CASE WHEN purge_after = ? THEN files_queued ELSE 0 END, "
                        + "archive_id = CASE WHEN purge_after = ? THEN archive_id ELSE NULL END, error_code = NULL, error = NULL, "
                        + "runner = ?, started_at = ?, heartbeat = ?, finished_at = NULL "
                        + "WHERE tenant_key = ? AND runner " + (old.getOwner() == null ? "IS NULL" : "= ?") + " AND heartbeat = ? "
                        + "AND (status <> ? OR heartbeat < ?)",
                params(job, now, old, sameRemoval));
        return updated == 1;
    }

    private Object[] params(PurgeJob job, long now, PurgeJob old, boolean sameRemoval) {
        long startedAt = sameRemoval && old.getStartedAt() > 0 ? old.getStartedAt() : now;
        java.util.List<Object> values = new java.util.ArrayList<>(java.util.Arrays.asList(job.getOnivTenantId(), PurgeJob.PURGING,
                PurgeJob.STAGE_QUEUED, job.getPurgeAfter(), job.getReason(), job.getPurgeAfter(), job.getPurgeAfter(), job.getOwner(),
                startedAt, now, job.getTenantKey()));
        if (old.getOwner() != null) values.add(old.getOwner());
        values.add(old.getHeartbeat());
        values.add(PurgeJob.PURGING);
        values.add(now - STALE.toMillis());
        return values.toArray();
    }

    private void insert(PurgeJob job, long now) {
        jdbc.update("INSERT INTO " + TABLE + " (tenant_key, oniv_tenant_id, status, stage, purge_after, reason, runner, started_at, "
                        + "heartbeat) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", job.getTenantKey(), job.getOnivTenantId(), PurgeJob.PURGING,
                PurgeJob.STAGE_QUEUED, job.getPurgeAfter(), job.getReason(), job.getOwner(), now, now);
    }

    /** tahap baru + heartbeat; false = job sudah diambil pelari lain (berhenti) */
    public boolean stage(String tenantKey, String owner, String stage, long now) {
        return jdbc.update("UPDATE " + TABLE + " SET stage = ?, heartbeat = ? WHERE tenant_key = ? AND runner = ? AND status = ?",
                stage, now, tenantKey, owner, PurgeJob.PURGING) == 1;
    }

    public boolean heartbeat(String tenantKey, String owner, long now) {
        return jdbc.update("UPDATE " + TABLE + " SET heartbeat = ? WHERE tenant_key = ? AND runner = ? AND status = ?",
                now, tenantKey, owner, PurgeJob.PURGING) == 1;
    }

    public void filesQueued(String tenantKey, int files) {
        jdbc.update("UPDATE " + TABLE + " SET files_queued = ? WHERE tenant_key = ?", files, tenantKey);
    }

    public void archived(String tenantKey, String archiveId) {
        jdbc.update("UPDATE " + TABLE + " SET archive_id = ? WHERE tenant_key = ?", archiveId, tenantKey);
    }

    public void finish(String tenantKey, String owner, String mode, long now) {
        jdbc.update("UPDATE " + TABLE + " SET status = ?, stage = ?, purge_mode = ?, finished_at = ?, heartbeat = ? "
                + "WHERE tenant_key = ? AND runner = ?", PurgeJob.PURGED, PurgeJob.STAGE_DONE, mode, now, now, tenantKey, owner);
    }

    public void fail(String tenantKey, String owner, Integer code, String error, long now) {
        String message = error == null ? null : error.length() > 1000 ? error.substring(0, 1000) : error;
        jdbc.update("UPDATE " + TABLE + " SET status = ?, error_code = ?, error = ?, finished_at = ?, heartbeat = ? "
                + "WHERE tenant_key = ? AND runner = ?", PurgeJob.FAILED, code, message, now, now, tenantKey, owner);
    }

    /** job berjalan yang pelarinya mati (heartbeat basi): diambil lagi oleh pemeriksa berkala */
    public List<PurgeJob> stale(long now) {
        return jdbc.query("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE status = ? AND heartbeat < ?", ROW,
                PurgeJob.PURGING, now - STALE.toMillis());
    }

    /** baris terhapus per tabel, urut hapus */
    public Map<String, Long> tables(String tenantKey) {
        Map<String, Long> tables = new LinkedHashMap<>();
        jdbc.query("SELECT table_name, rows_deleted FROM " + TABLES + " WHERE tenant_key = ? ORDER BY ordinal_no",
                rs -> {
                    tables.put(rs.getString(1), rs.getLong(2));
                }, tenantKey);
        return tables;
    }

    /** progres per tabel yang disimpan tiap batch, sekaligus heartbeat pelari */
    public DeleteProgress progress(String tenantKey, String owner, java.util.function.LongSupplier clock) {
        return new DeleteProgress() {
            @Override
            public boolean done(String table) {
                List<Integer> done = jdbc.queryForList("SELECT done FROM " + TABLES + " WHERE tenant_key = ? AND table_name = ?",
                        Integer.class, tenantKey, table);
                return !done.isEmpty() && done.get(0) == 1;
            }

            @Override
            public void deleted(String table, long rows, boolean finished) {
                int updated = jdbc.update("UPDATE " + TABLES + " SET rows_deleted = rows_deleted + ?, done = ? "
                        + "WHERE tenant_key = ? AND table_name = ?", rows, finished ? 1 : 0, tenantKey, table);
                if (updated == 0) {
                    Integer position = jdbc.queryForObject("SELECT COUNT(*) FROM " + TABLES + " WHERE tenant_key = ?",
                            Integer.class, tenantKey);
                    jdbc.update("INSERT INTO " + TABLES + " (tenant_key, table_name, ordinal_no, rows_deleted, done) VALUES (?, ?, ?, ?, ?)",
                            tenantKey, table, position, rows, finished ? 1 : 0);
                }
                if (!heartbeat(tenantKey, owner, clock.getAsLong())) {
                    throw new PurgeTakenOverException(tenantKey);
                }
            }
        };
    }

    /** job diambil pelari lain (heartbeat basi lalu diklaim ulang): pelari ini berhenti tanpa mengubah status */
    public static class PurgeTakenOverException extends RuntimeException {
        public PurgeTakenOverException(String tenantKey) {
            super("purge tenant " + tenantKey + " diambil alih instance lain");
        }
    }
}
