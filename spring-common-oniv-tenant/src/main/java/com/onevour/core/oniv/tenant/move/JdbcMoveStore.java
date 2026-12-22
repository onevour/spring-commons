package com.onevour.core.oniv.tenant.move;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import javax.sql.DataSource;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Tabel pindah DB di database utama, dibuat library (DDL yang sama untuk PostgreSQL dan MariaDB). Bukan peta tenant:
 * hanya catatan pekerjaan pindah DB.
 * <ul>
 * <li>{@value #TABLE}: satu baris per tenant: tahap, asal, tujuan, angka progres pindah online;</li>
 * <li>{@value #TABLES} (2.6.0): progres salin keyset per tabel, supaya salin online yang terputus lanjut dari
 * {@code last_pk}.</li>
 * </ul>
 */
public class JdbcMoveStore implements MoveStore {

    /** nama tabel; bukan data tenant, jadi {@link TenantTables#columns} tidak pernah menyebutnya */
    public static final String TABLE = "oniv_tenant_move";

    /** progres salin online per tabel */
    public static final String TABLES = "oniv_tenant_move_table";

    static final String DDL = "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
            + "tenant_key VARCHAR(128) NOT NULL PRIMARY KEY, stage VARCHAR(16) NOT NULL, "
            + "engine VARCHAR(16) NOT NULL, source_node VARCHAR(64) NOT NULL, source_database VARCHAR(64) NOT NULL, "
            + "source_host VARCHAR(253) NOT NULL, source_port INT NOT NULL, source_tier VARCHAR(16) NOT NULL, "
            + "target_node VARCHAR(64) NOT NULL, target_database VARCHAR(64) NOT NULL, target_host VARCHAR(253) NOT NULL, "
            + "target_port INT NOT NULL, target_tier VARCHAR(16) NOT NULL, error VARCHAR(500), updated_at BIGINT NOT NULL)";

    /** 2.6.0: kolom pindah online, ditambahkan ke tabel 2.5.0 */
    static final List<String> ADD_ONLINE = Arrays.asList(
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS online SMALLINT NOT NULL DEFAULT 0",
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS synced SMALLINT NOT NULL DEFAULT 0",
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS rows_copied BIGINT NOT NULL DEFAULT 0",
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS tables_done INT NOT NULL DEFAULT 0",
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS tables_total INT NOT NULL DEFAULT 0",
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS pending_changes BIGINT NOT NULL DEFAULT 0",
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS round_no BIGINT NOT NULL DEFAULT 0",
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS started_at BIGINT NOT NULL DEFAULT 0",
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS cutover_at BIGINT NOT NULL DEFAULT 0",
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS full_copy_tables INT NOT NULL DEFAULT 0",
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS full_copy_rows BIGINT NOT NULL DEFAULT 0",
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS cutover_estimate_seconds BIGINT NOT NULL DEFAULT 0",
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS owner VARCHAR(64)",
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS heartbeat BIGINT NOT NULL DEFAULT 0",
            // ** 2.6.1: pindah wajib TLS terverifikasi
            "ALTER TABLE " + TABLE + " ADD COLUMN IF NOT EXISTS tls_required SMALLINT NOT NULL DEFAULT 0");

    static final String TABLES_DDL = "CREATE TABLE IF NOT EXISTS " + TABLES + " ("
            + "tenant_key VARCHAR(128) NOT NULL, table_name VARCHAR(64) NOT NULL, ordinal_no INT NOT NULL, "
            + "copy_mode VARCHAR(16) NOT NULL, last_pk VARCHAR(4000), rows_copied BIGINT NOT NULL DEFAULT 0, "
            + "done SMALLINT NOT NULL DEFAULT 0, PRIMARY KEY (tenant_key, table_name))";

    private static final String COLUMNS = "tenant_key, stage, engine, source_node, source_database, source_host, source_port, "
            + "source_tier, target_node, target_database, target_host, target_port, target_tier, error, updated_at, online, synced, "
            + "rows_copied, tables_done, tables_total, pending_changes, round_no, started_at, cutover_at, "
            + "full_copy_tables, full_copy_rows, cutover_estimate_seconds, tls_required";

    private static final RowMapper<MoveRecord> ROW = (rs, i) -> {
        MoveRecord record = new MoveRecord();
        record.setTenantKey(rs.getString("tenant_key"));
        record.setStage(MoveStage.valueOf(rs.getString("stage")));
        record.setEngine(rs.getString("engine"));
        record.setSourceNode(rs.getString("source_node"));
        record.setSourceDatabase(rs.getString("source_database"));
        record.setSourceHost(rs.getString("source_host"));
        record.setSourcePort(rs.getInt("source_port"));
        record.setSourceTier(rs.getString("source_tier"));
        record.setTargetNode(rs.getString("target_node"));
        record.setTargetDatabase(rs.getString("target_database"));
        record.setTargetHost(rs.getString("target_host"));
        record.setTargetPort(rs.getInt("target_port"));
        record.setTargetTier(rs.getString("target_tier"));
        record.setError(rs.getString("error"));
        record.setUpdatedAt(rs.getLong("updated_at"));
        record.setOnline(rs.getInt("online") == 1);
        record.setSynced(rs.getInt("synced") == 1);
        record.setRowsCopied(rs.getLong("rows_copied"));
        record.setTablesDone(rs.getInt("tables_done"));
        record.setTablesTotal(rs.getInt("tables_total"));
        record.setPendingChanges(rs.getLong("pending_changes"));
        record.setRounds(rs.getLong("round_no"));
        record.setStartedAt(rs.getLong("started_at"));
        record.setCutoverAt(rs.getLong("cutover_at"));
        record.setFullCopyTables(rs.getInt("full_copy_tables"));
        record.setFullCopyRows(rs.getLong("full_copy_rows"));
        record.setCutoverEstimateSeconds(rs.getLong("cutover_estimate_seconds"));
        record.setTlsRequired(rs.getInt("tls_required") == 1);
        return record;
    };

    private static final RowMapper<MoveTableProgress> TABLE_ROW = (rs, i) -> {
        MoveTableProgress progress = new MoveTableProgress();
        progress.setTableName(rs.getString("table_name"));
        progress.setOrdinal(rs.getInt("ordinal_no"));
        progress.setMode(MoveTableProgress.Mode.valueOf(rs.getString("copy_mode")));
        progress.setLastPk(rs.getString("last_pk"));
        progress.setRowsCopied(rs.getLong("rows_copied"));
        progress.setDone(rs.getInt("done") == 1);
        return progress;
    };

    private final JdbcTemplate jdbc;

    public JdbcMoveStore(DataSource mainDataSource) {
        this.jdbc = new JdbcTemplate(mainDataSource);
        jdbc.execute(DDL);
        for (String each : ADD_ONLINE) jdbc.execute(each);
        jdbc.execute(TABLES_DDL);
    }

    @Override
    public Optional<MoveRecord> find(String tenantKey) {
        List<MoveRecord> rows = jdbc.query("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE tenant_key = ?", ROW, tenantKey);
        return rows.stream().findFirst();
    }

    @Override
    public List<MoveRecord> running() {
        return jdbc.query("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE stage NOT IN ('DONE', 'FAILED')", ROW);
    }

    @Override
    public void save(MoveRecord r) {
        Object[] values = {r.getStage().name(), r.getEngine(), r.getSourceNode(), r.getSourceDatabase(), r.getSourceHost(),
                r.getSourcePort(), r.getSourceTier(), r.getTargetNode(), r.getTargetDatabase(), r.getTargetHost(),
                r.getTargetPort(), r.getTargetTier(), r.getError(), r.getUpdatedAt(), flag(r.isOnline()), flag(r.isSynced()),
                r.getRowsCopied(), r.getTablesDone(), r.getTablesTotal(), r.getPendingChanges(), r.getRounds(), r.getStartedAt(),
                r.getCutoverAt(), r.getFullCopyTables(), r.getFullCopyRows(), r.getCutoverEstimateSeconds(), flag(r.isTlsRequired()),
                r.getTenantKey()};
        int updated = jdbc.update("UPDATE " + TABLE + " SET stage = ?, engine = ?, source_node = ?, source_database = ?, "
                + "source_host = ?, source_port = ?, source_tier = ?, target_node = ?, target_database = ?, target_host = ?, "
                + "target_port = ?, target_tier = ?, error = ?, updated_at = ?, online = ?, synced = ?, rows_copied = ?, "
                + "tables_done = ?, tables_total = ?, pending_changes = ?, round_no = ?, started_at = ?, cutover_at = ?, "
                + "full_copy_tables = ?, full_copy_rows = ?, cutover_estimate_seconds = ?, tls_required = ? WHERE tenant_key = ?", values);
        if (updated == 0) {
            jdbc.update("INSERT INTO " + TABLE + " (stage, engine, source_node, source_database, source_host, source_port, "
                    + "source_tier, target_node, target_database, target_host, target_port, target_tier, error, updated_at, "
                    + "online, synced, rows_copied, tables_done, tables_total, pending_changes, round_no, started_at, cutover_at, "
                    + "full_copy_tables, full_copy_rows, cutover_estimate_seconds, tls_required, tenant_key) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", values);
        }
    }

    // ** bersyarat: cutover dari instance lain dan salin yang berjalan tidak saling menimpa tahap
    @Override
    public boolean transition(String tenantKey, MoveStage from, MoveStage to, long now) {
        String cutover = to == MoveStage.CUTOVER ? ", cutover_at = ?" : "";
        Object[] values = to == MoveStage.CUTOVER ? new Object[]{to.name(), now, now, tenantKey, from.name()}
                : new Object[]{to.name(), now, tenantKey, from.name()};
        return jdbc.update("UPDATE " + TABLE + " SET stage = ?, error = NULL, updated_at = ?" + cutover
                + " WHERE tenant_key = ? AND stage = ?", values) == 1;
    }

    @Override
    public List<MoveRecord> failedOnline(long since) {
        return jdbc.query("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE online = 1 AND stage = 'FAILED' AND updated_at >= ?", ROW,
                since);
    }

    @Override
    public void progress(MoveRecord r) {
        jdbc.update("UPDATE " + TABLE + " SET synced = ?, rows_copied = ?, tables_done = ?, tables_total = ?, pending_changes = ?, "
                        + "round_no = ?, full_copy_tables = ?, full_copy_rows = ?, cutover_estimate_seconds = ?, updated_at = ? WHERE tenant_key = ?",
                flag(r.isSynced()), r.getRowsCopied(), r.getTablesDone(), r.getTablesTotal(), r.getPendingChanges(), r.getRounds(),
                r.getFullCopyTables(), r.getFullCopyRows(), r.getCutoverEstimateSeconds(), r.getUpdatedAt(), r.getTenantKey());
    }

    @Override
    public boolean claims() {
        return true;
    }

    // ** satu pemilik di banyak instance: UPDATE bersyarat, hanya satu instance yang mendapat 1 baris
    @Override
    public boolean claim(String tenantKey, String owner, long now, long staleBefore) {
        return jdbc.update("UPDATE " + TABLE + " SET owner = ?, heartbeat = ? WHERE tenant_key = ? "
                + "AND (owner IS NULL OR owner = ? OR heartbeat < ?)", owner, now, tenantKey, owner, staleBefore) == 1;
    }

    @Override
    public boolean heartbeat(String tenantKey, String owner, long now) {
        return jdbc.update("UPDATE " + TABLE + " SET heartbeat = ? WHERE tenant_key = ? AND owner = ?", now, tenantKey, owner) == 1;
    }

    @Override
    public void unclaim(String tenantKey, String owner) {
        jdbc.update("UPDATE " + TABLE + " SET owner = NULL WHERE tenant_key = ? AND owner = ?", tenantKey, owner);
    }

    @Override
    public List<MoveTableProgress> tables(String tenantKey) {
        return jdbc.query("SELECT table_name, ordinal_no, copy_mode, last_pk, rows_copied, done FROM " + TABLES
                + " WHERE tenant_key = ? ORDER BY ordinal_no", TABLE_ROW, tenantKey);
    }

    @Override
    public void saveTable(String tenantKey, MoveTableProgress p) {
        int updated = jdbc.update("UPDATE " + TABLES + " SET ordinal_no = ?, copy_mode = ?, last_pk = ?, rows_copied = ?, done = ? "
                        + "WHERE tenant_key = ? AND table_name = ?", p.getOrdinal(), p.getMode().name(), p.getLastPk(), p.getRowsCopied(),
                flag(p.isDone()), tenantKey, p.getTableName());
        if (updated == 0) {
            jdbc.update("INSERT INTO " + TABLES + " (ordinal_no, copy_mode, last_pk, rows_copied, done, tenant_key, table_name) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?)", p.getOrdinal(), p.getMode().name(), p.getLastPk(), p.getRowsCopied(),
                    flag(p.isDone()), tenantKey, p.getTableName());
        }
    }

    @Override
    public void clearTables(String tenantKey) {
        jdbc.update("DELETE FROM " + TABLES + " WHERE tenant_key = ?", tenantKey);
    }

    private static int flag(boolean value) {
        return value ? 1 : 0;
    }
}
