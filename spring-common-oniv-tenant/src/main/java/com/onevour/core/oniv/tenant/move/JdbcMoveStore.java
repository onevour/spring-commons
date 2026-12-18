package com.onevour.core.oniv.tenant.move;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import javax.sql.DataSource;
import java.util.List;
import java.util.Optional;

/**
 * Tabel oniv_tenant_move di database utama, dibuat library (DDL yang sama untuk PostgreSQL dan MariaDB). Bukan peta
 * tenant: hanya catatan pekerjaan pindah DB.
 */
public class JdbcMoveStore implements MoveStore {

    /** nama tabel; bukan data tenant, jadi {@link TenantTables#columns} tidak pernah menyebutnya */
    public static final String TABLE = "oniv_tenant_move";

    static final String DDL = "CREATE TABLE IF NOT EXISTS " + TABLE + " ("
            + "tenant_key VARCHAR(128) NOT NULL PRIMARY KEY, stage VARCHAR(16) NOT NULL, "
            + "engine VARCHAR(16) NOT NULL, source_node VARCHAR(64) NOT NULL, source_database VARCHAR(64) NOT NULL, "
            + "source_host VARCHAR(253) NOT NULL, source_port INT NOT NULL, source_tier VARCHAR(16) NOT NULL, "
            + "target_node VARCHAR(64) NOT NULL, target_database VARCHAR(64) NOT NULL, target_host VARCHAR(253) NOT NULL, "
            + "target_port INT NOT NULL, target_tier VARCHAR(16) NOT NULL, error VARCHAR(500), updated_at BIGINT NOT NULL)";

    private static final String COLUMNS = "tenant_key, stage, engine, source_node, source_database, source_host, source_port, "
            + "source_tier, target_node, target_database, target_host, target_port, target_tier, error, updated_at";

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
        return record;
    };

    private final JdbcTemplate jdbc;

    public JdbcMoveStore(DataSource mainDataSource) {
        this.jdbc = new JdbcTemplate(mainDataSource);
        jdbc.execute(DDL);
    }

    @Override
    public Optional<MoveRecord> find(String tenantKey) {
        List<MoveRecord> rows = jdbc.query("SELECT " + COLUMNS + " FROM oniv_tenant_move WHERE tenant_key = ?", ROW, tenantKey);
        return rows.stream().findFirst();
    }

    @Override
    public List<MoveRecord> running() {
        return jdbc.query("SELECT " + COLUMNS + " FROM oniv_tenant_move WHERE stage NOT IN ('DONE', 'FAILED')", ROW);
    }

    @Override
    public void save(MoveRecord r) {
        Object[] values = {r.getStage().name(), r.getEngine(), r.getSourceNode(), r.getSourceDatabase(), r.getSourceHost(),
                r.getSourcePort(), r.getSourceTier(), r.getTargetNode(), r.getTargetDatabase(), r.getTargetHost(),
                r.getTargetPort(), r.getTargetTier(), r.getError(), r.getUpdatedAt(), r.getTenantKey()};
        int updated = jdbc.update("UPDATE oniv_tenant_move SET stage = ?, engine = ?, source_node = ?, source_database = ?, "
                + "source_host = ?, source_port = ?, source_tier = ?, target_node = ?, target_database = ?, target_host = ?, "
                + "target_port = ?, target_tier = ?, error = ?, updated_at = ? WHERE tenant_key = ?", values);
        if (updated == 0) {
            jdbc.update("INSERT INTO oniv_tenant_move (stage, engine, source_node, source_database, source_host, source_port, "
                    + "source_tier, target_node, target_database, target_host, target_port, target_tier, error, updated_at, "
                    + "tenant_key) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", values);
        }
    }
}
