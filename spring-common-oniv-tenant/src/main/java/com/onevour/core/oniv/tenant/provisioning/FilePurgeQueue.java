package com.onevour.core.oniv.tenant.provisioning;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Antrean file tenant yang dihapus setelah purge: tabel {@value #TABLE} di database utama aplikasi, dibuat library (DDL
 * sama untuk PostgreSQL dan MariaDB 10.6+). Bukan data tenant, jadi tidak pernah ikut dipindah / dihapus tenant.
 * <p>
 * Status: WAITING (dikumpulkan, baris tenant belum terhapus) → PENDING (baris terhapus, siap dihapus worker) → RUNNING
 * (diklaim satu worker) → DONE, atau FAILED setelah batas percobaan. Purge yang gagal di tengah meninggalkan WAITING
 * yang tidak pernah dihapus worker; purge ulang menambah yang belum ada lalu melepas semuanya.
 */
public class FilePurgeQueue {

    public static final String TABLE = "oniv_tenant_file_purge";

    public static final String WAITING = "WAITING";
    public static final String PENDING = "PENDING";
    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String FAILED = "FAILED";

    static final String DDL = "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
            + "id VARCHAR(36) NOT NULL PRIMARY KEY, tenant_key VARCHAR(128) NOT NULL, store VARCHAR(32) NOT NULL, "
            + "object_key VARCHAR(1024) NOT NULL, status VARCHAR(16) NOT NULL, attempts INT NOT NULL, "
            + "last_error VARCHAR(500), next_attempt_at BIGINT NOT NULL, created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL, "
            + "archive_id VARCHAR(160))";

    /** 2.5.0: arsip tujuan file sebelum dihapus (prod); tabel 2.4.1 ditambah kolomnya */
    static final String ADD_ARCHIVE = "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS archive_id VARCHAR(160)";

    static final String INDEX_DUE = "CREATE INDEX IF NOT EXISTS ix_" + TABLE + "_due ON " + TABLE + " (status, next_attempt_at)";
    static final String INDEX_TENANT = "CREATE INDEX IF NOT EXISTS ix_" + TABLE + "_tenant ON " + TABLE + " (tenant_key, status)";

    /** satu file yang diklaim worker */
    public static final class Claimed {
        public final String id;
        public final String tenantKey;
        public final TenantFile file;
        public final int attempts;
        /** arsip tujuan file sebelum dihapus; null = langsung dihapus */
        public final String archiveId;

        public Claimed(String id, String tenantKey, TenantFile file, int attempts) {
            this(id, tenantKey, file, attempts, null);
        }

        public Claimed(String id, String tenantKey, TenantFile file, int attempts, String archiveId) {
            this.id = id;
            this.tenantKey = tenantKey;
            this.file = file;
            this.attempts = attempts;
            this.archiveId = archiveId;
        }
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public FilePurgeQueue(DataSource mainDataSource) {
        this.jdbc = new JdbcTemplate(mainDataSource);
        this.transaction = new TransactionTemplate(new DataSourceTransactionManager(mainDataSource));
        jdbc.execute(DDL);
        jdbc.execute(ADD_ARCHIVE);
        jdbc.execute(INDEX_DUE);
        jdbc.execute(INDEX_TENANT);
    }

    /** batch simpan file purge; seeder mengalirkan file, library menyimpan per {@value} file (memori tetap kecil) */
    public static final int HOLD_BATCH = 1_000;

    /**
     * simpan satu batch file tenant (paling banyak {@link #HOLD_BATCH}) sebagai WAITING sebelum barisnya dihapus; file
     * yang sudah menunggu (purge diulang) tidak digandakan. Dicek per batch, tidak memuat semua file tenant.
     */
    public int hold(String tenantKey, Collection<TenantFile> files, long now) {
        Set<TenantFile> unique = new LinkedHashSet<>(files);
        if (unique.isEmpty()) return 0;
        Set<String> keys = new HashSet<>();
        for (TenantFile file : unique) keys.add(file.getKey());
        StringBuilder marks = new StringBuilder();
        List<Object> params = new ArrayList<>();
        params.add(tenantKey);
        params.add(WAITING);
        for (String key : keys) {
            marks.append(marks.length() == 0 ? "?" : ", ?");
            params.add(key);
        }
        Set<TenantFile> waiting = new HashSet<>(jdbc.query("SELECT store, object_key FROM " + TABLE
                        + " WHERE tenant_key = ? AND status = ? AND object_key IN (" + marks + ")",
                (rs, i) -> new TenantFile(rs.getString(1), rs.getString(2)), params.toArray()));
        List<Object[]> rows = new ArrayList<>();
        for (TenantFile file : unique) {
            if (waiting.contains(file)) continue;
            rows.add(new Object[]{UUID.randomUUID().toString(), tenantKey, file.getStore(), file.getKey(), WAITING, 0, now, now, now});
        }
        if (rows.isEmpty()) return 0;
        jdbc.batchUpdate("INSERT INTO " + TABLE + " (id, tenant_key, store, object_key, status, attempts, next_attempt_at, "
                + "created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)", rows);
        return rows.size();
    }

    /** baris tenant sudah terhapus: semua file WAITING tenant siap dihapus worker */
    public int release(String tenantKey, long now) {
        return release(tenantKey, null, now);
    }

    /** sama dengan {@link #release(String, long)}; {@code archiveId} terisi = worker menyalin file ke arsip dulu */
    public int release(String tenantKey, String archiveId, long now) {
        return jdbc.update("UPDATE " + TABLE + " SET status = ?, next_attempt_at = ?, updated_at = ?, archive_id = ? "
                + "WHERE tenant_key = ? AND status = ?", PENDING, now, now, archiveId, tenantKey, WAITING);
    }

    /** file tenant yang belum selesai dihapus (PENDING / RUNNING) */
    public long pending(String tenantKey) {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM " + TABLE + " WHERE tenant_key = ? AND status IN (?, ?)",
                Long.class, tenantKey, PENDING, RUNNING);
        return count == null ? 0 : count;
    }

    /** jumlah per status, semua tenant (untuk log / pemantauan) */
    public Map<String, Long> counts() {
        Map<String, Long> counts = new LinkedHashMap<>();
        jdbc.query("SELECT status, COUNT(*) FROM " + TABLE + " GROUP BY status",
                rs -> {
                    counts.put(rs.getString(1), rs.getLong(2));
                });
        return counts;
    }

    /** RUNNING yang tidak pernah selesai (instance mati di tengah) dikembalikan ke PENDING */
    public int reclaim(long staleBefore, long now) {
        return jdbc.update("UPDATE " + TABLE + " SET status = ?, next_attempt_at = ?, updated_at = ? WHERE status = ? AND updated_at < ?",
                PENDING, now, now, RUNNING, staleBefore);
    }

    /**
     * klaim file yang jatuh tempo: SELECT .. FOR UPDATE SKIP LOCKED lalu RUNNING dalam satu transaksi, aman untuk banyak
     * instance aplikasi sekaligus (baris yang sedang dikunci instance lain dilewati)
     */
    public List<Claimed> claim(int limit, long now) {
        List<Claimed> claimed = transaction.execute(status -> {
            List<Claimed> rows = jdbc.query("SELECT id, tenant_key, store, object_key, attempts, archive_id FROM " + TABLE
                            + " WHERE status = ? AND next_attempt_at <= ? ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED",
                    (rs, i) -> new Claimed(rs.getString(1), rs.getString(2), new TenantFile(rs.getString(3), rs.getString(4)),
                            rs.getInt(5), rs.getString(6)), PENDING, now, limit);
            List<Object[]> updates = new ArrayList<>();
            for (Claimed row : rows) updates.add(new Object[]{RUNNING, now, row.id});
            if (!updates.isEmpty()) {
                jdbc.batchUpdate("UPDATE " + TABLE + " SET status = ?, updated_at = ? WHERE id = ?", updates);
            }
            return rows;
        });
        return claimed == null ? new ArrayList<>() : claimed;
    }

    public void done(String id, int attempts, long now) {
        jdbc.update("UPDATE " + TABLE + " SET status = ?, attempts = ?, last_error = NULL, updated_at = ? WHERE id = ?",
                DONE, attempts, now, id);
    }

    public void retry(String id, int attempts, String error, long nextAttemptAt, long now) {
        jdbc.update("UPDATE " + TABLE + " SET status = ?, attempts = ?, last_error = ?, next_attempt_at = ?, updated_at = ? WHERE id = ?",
                PENDING, attempts, error(error), nextAttemptAt, now, id);
    }

    public void failed(String id, int attempts, String error, long now) {
        jdbc.update("UPDATE " + TABLE + " SET status = ?, attempts = ?, last_error = ?, updated_at = ? WHERE id = ?",
                FAILED, attempts, error(error), now, id);
    }

    private static String error(String error) {
        if (error == null) return null;
        return error.length() > 500 ? error.substring(0, 500) : error;
    }
}
