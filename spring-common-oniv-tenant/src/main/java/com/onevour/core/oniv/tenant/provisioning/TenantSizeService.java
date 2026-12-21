package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantContext;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.dialect.DatabaseDialect;
import com.onevour.core.oniv.tenant.move.MovePurpose;
import com.onevour.core.oniv.tenant.move.TenantCursor;
import com.onevour.core.oniv.tenant.move.TenantDataMover;
import com.onevour.core.oniv.tenant.move.TenantTable;
import com.onevour.core.oniv.tenant.provisioning.payload.TenantSizeResult;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;

/**
 * Ukuran data satu tenant (oniv mengukur mingguan; ambang tenant besar 10 GB peringatan / 20 GB wajib DEDICATED). Database
 * khusus tenant = ukuran database; database bersama = per tabel daftar PURGE: COUNT baris tenant (memakai indeks tenant)
 * x rata-rata byte per baris tabel dari statistik engine. Hanya membaca.
 */
@Slf4j
public class TenantSizeService {

    private final TenantRouting routing;
    private final DatabaseDialect dialect;
    private final TenantDataMover mover;
    private final Clock clock;

    public TenantSizeService(TenantRouting routing, DatabaseDialect dialect, TenantDataMover mover, Clock clock) {
        this.routing = routing;
        this.dialect = dialect;
        this.mover = mover;
        this.clock = clock;
    }

    public TenantSizeResult size(String tenantKey) {
        long started = clock.millis();
        RoutedTenant tenant = routing.find(tenantKey).filter(t -> tenantKey.equals(t.getTenantKey()))
                .orElseThrow(() -> new TenantDatabaseException(404, "tenant " + tenantKey + " tidak terdaftar"));
        if (tenant.getPlacement() == null) throw new TenantDatabaseException(404, "tenant " + tenantKey + " belum punya database");
        DataSource dataSource = routing.dataSource(tenant);
        TenantSizeResult result = new TenantSizeResult();
        result.setTenantKey(tenantKey);
        result.setTier(tenant.getPlacement().getTier().name());
        boolean own = TenantPurgeService.ownsDatabase(routing, tenant);
        try {
            TenantContext.run(tenantKey, () -> {
                try (Connection connection = dataSource.getConnection()) {
                    boolean auto = connection.getAutoCommit();
                    connection.setAutoCommit(false);
                    try {
                        measure(connection, tenant, own, result);
                        connection.commit();
                    } finally {
                        connection.setAutoCommit(auto);
                    }
                } catch (SQLException e) {
                    throw new IllegalStateException(e.getMessage(), e);
                }
            });
        } catch (IllegalStateException e) {
            throw new TenantDatabaseException(503, "ukur tenant " + tenantKey + " gagal: " + e.getMessage(), e);
        }
        result.setMeasuredAt(clock.instant().toString());
        result.setDurationMs(Math.max(0, clock.millis() - started));
        log.info("ukuran tenant {}: {} byte ({}), {} baris", tenantKey, result.getBytes(), result.getMethod(), result.getRows());
        return result;
    }

    private void measure(Connection connection, RoutedTenant tenant, boolean own, TenantSizeResult result) throws SQLException {
        mover.prepare(connection);
        List<TenantTable> tables = mover.tables(connection, tenant, MovePurpose.PURGE);
        long bytes = 0;
        long rows = 0;
        for (TenantTable table : tables) {
            long[] stats = dialect.tableStats(connection, table.getName());
            if (stats == null) continue;
            mover.prepare(connection);
            long tenantRows = count(connection, table);
            TenantSizeResult.Table entry = new TenantSizeResult.Table();
            entry.setRows(tenantRows);
            long estimated = stats[1] > 0 ? stats[1] : Math.max(tenantRows, 1);
            entry.setBytes(tenantRows == 0 ? 0 : (long) ((double) stats[0] * Math.min(1.0, (double) tenantRows / estimated)));
            result.getTables().put(table.getName(), entry);
            bytes += entry.getBytes();
            rows += tenantRows;
            if (tenantRows > result.getLargestTableRows()) {
                result.setLargestTable(table.getName());
                result.setLargestTableRows(tenantRows);
            }
        }
        result.setRows(rows);
        if (own) {
            result.setMethod(TenantSizeResult.DATABASE);
            result.setBytes(dialect.databaseBytes(connection));
        } else {
            result.setMethod(TenantSizeResult.ESTIMATE);
            result.setBytes(bytes);
        }
    }

    private long count(Connection connection, TenantTable table) throws SQLException {
        String filter = table.getWhere() == null ? "" : " WHERE " + table.getWhere();
        long[] rows = {0};
        TenantCursor.forEach(connection, "SELECT COUNT(*) FROM " + dialect.quote(table.getName()) + filter, table.getParams(),
                row -> rows[0] = row.getLong(1));
        return rows[0];
    }
}
