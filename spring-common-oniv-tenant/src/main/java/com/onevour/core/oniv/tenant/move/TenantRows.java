package com.onevour.core.oniv.tenant.move;

import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.dialect.DatabaseDialect;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Salin dan hapus baris tenant antar database, sama di semua aplikasi. Aplikasi hanya menyebut tabel dan syarat baris
 * ({@link TenantDataMover#tables}); library menyalin per batch:
 * <ul>
 * <li>asal dibaca dalam satu transaksi baca (satu snapshot), bertahap per {@value #BATCH} baris;</li>
 * <li>tujuan ditulis dan di-commit per {@value #BATCH} baris, sehingga tenant besar tidak menahan satu transaksi
 * panjang di server tujuan (juga server lain / jarak jauh);</li>
 * <li>trigger aplikasi (PostgreSQL) dimatikan hanya di dalam transaksi batch itu;</li>
 * <li>jumlah baris per tabel dicocokkan, lalu sequence tujuan dinaikkan;</li>
 * <li>gagal di tengah = semua baris tenant yang sudah masuk tujuan dihapus lagi, lalu error dilempar: tujuan kembali
 * seperti semula dan tenant tetap di asal.</li>
 * </ul>
 */
@Slf4j
public class TenantRows {

    /** baris per batch tulis (dan per fetch baca) */
    public static final int BATCH = 500;

    private final DatabaseDialect dialect;

    private final TenantDataMover mover;

    public TenantRows(DatabaseDialect dialect, TenantDataMover mover) {
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.mover = Objects.requireNonNull(mover, "mover");
    }

    /**
     * salin semua baris tenant dari asal ke tujuan. Tujuan sudah dimigrasi; tabel yang sudah berisi baris tenant ini
     * menggagalkan salin (kecuali {@link TenantTable#onlyIfTargetEmpty()}, yang dilewati).
     *
     * @return jumlah baris yang disalin
     */
    public long copy(DataSource source, DataSource target, RoutedTenant tenant) {
        String key = tenant.getTenantKey();
        try (Connection from = source.getConnection(); Connection to = target.getConnection()) {
            boolean fromAuto = from.getAutoCommit();
            boolean toAuto = to.getAutoCommit();
            from.setAutoCommit(false);
            from.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            to.setAutoCommit(false);
            execute(to, dialect.beforeMove());
            List<TenantTable> started = new ArrayList<>();
            try {
                mover.prepare(from);
                List<TenantTable> tables = mover.tables(from, tenant, MovePurpose.COPY);
                List<TenantTable> todo = check(to, tables, key);
                mover.prepare(to);
                mover.beforeCopy(from, to, todo);
                to.commit();
                long total = 0;
                for (TenantTable table : todo) {
                    started.add(table);
                    total += copyTable(from, to, table);
                }
                log.info("tenant {} disalin: {} baris, {} tabel", key, total, todo.size());
                return total;
            } catch (SQLException | RuntimeException e) {
                rollback(to);
                cleanup(to, started, key);
                throw e;
            } finally {
                rollback(from);
                execute(to, dialect.afterMove());
                from.setAutoCommit(fromAuto);
                to.setAutoCommit(toAuto);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("salin data tenant " + key + " gagal: " + e.getMessage(), e);
        }
    }

    /**
     * hapus baris tenant di satu database (asal setelah pindah, atau sisa salinan di tujuan), anak dulu, satu
     * transaksi per tabel
     *
     * @return jumlah baris yang dihapus
     */
    public long remove(DataSource dataSource, RoutedTenant tenant) {
        long total = 0;
        for (long rows : delete(dataSource, tenant, MovePurpose.REMOVE, DeleteProgress.NONE, DeleteThrottle.standard()).values()) {
            total += rows;
        }
        return total;
    }

    /**
     * hapus permanen semua baris tenant (purge): tabel dari {@link TenantDataMover#tables} dengan
     * {@link MovePurpose#PURGE}, anak dulu, satu transaksi per tabel. Aman diulang: baris yang sudah terhapus = 0.
     *
     * @return jumlah baris terhapus per tabel, urut hapus
     */
    public Map<String, Long> purge(DataSource dataSource, RoutedTenant tenant) {
        return purge(dataSource, tenant, DeleteProgress.NONE, DeleteThrottle.standard());
    }

    /**
     * hapus permanen bertahap: per tabel (anak dulu) per batch {@link DeleteThrottle#batch()} baris, satu transaksi pendek
     * per batch dengan batas waktu statement / kunci; tabel yang {@link DeleteProgress#done} dilewati (lanjut setelah
     * restart)
     *
     * @return baris terhapus per tabel pada panggilan ini, urut hapus
     */
    public Map<String, Long> purge(DataSource dataSource, RoutedTenant tenant, DeleteProgress progress, DeleteThrottle throttle) {
        return delete(dataSource, tenant, MovePurpose.PURGE, progress, throttle);
    }

    private Map<String, Long> delete(DataSource dataSource, RoutedTenant tenant, MovePurpose purpose, DeleteProgress progress,
                                     DeleteThrottle throttle) {
        String key = tenant.getTenantKey();
        try (Connection connection = dataSource.getConnection()) {
            boolean auto = connection.getAutoCommit();
            connection.setAutoCommit(false);
            execute(connection, dialect.beforeMove());
            try {
                mover.prepare(connection);
                List<TenantTable> tables = new ArrayList<>(mover.tables(connection, tenant, purpose));
                connection.commit();
                Collections.reverse(tables);
                Map<String, Long> deleted = new LinkedHashMap<>();
                long total = 0;
                for (TenantTable table : tables) {
                    if (progress.done(table.getName())) continue;
                    long rows = delete(connection, table, progress, throttle);
                    deleted.merge(table.getName(), rows, Long::sum);
                    total += rows;
                }
                log.info("tenant {} dihapus ({}): {} baris, {} tabel", key, purpose, total, tables.size());
                return deleted;
            } catch (SQLException | RuntimeException e) {
                rollback(connection);
                throw e;
            } finally {
                execute(connection, dialect.resetBatchTimeouts());
                execute(connection, dialect.afterMove());
                connection.setAutoCommit(auto);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("hapus data tenant " + key + " gagal: " + e.getMessage(), e);
        }
    }

    /** tabel yang akan disalin; tujuan yang sudah berisi baris tenant = gagal sebelum ada yang ditulis */
    private List<TenantTable> check(Connection to, List<TenantTable> tables, String key) throws SQLException {
        mover.prepare(to);
        List<TenantTable> todo = new ArrayList<>();
        for (TenantTable table : tables) {
            if (!table.isCopied()) continue;
            long existing = count(to, table);
            if (existing == 0) {
                todo.add(table);
            } else if (!table.isOnlyIfTargetEmpty()) {
                throw new IllegalStateException("database tujuan sudah berisi " + existing + " baris tenant " + key + " di tabel "
                        + table.getName());
            }
        }
        to.commit();
        return todo;
    }

    private long copyTable(Connection from, Connection to, TenantTable table) throws SQLException {
        long expected = count(from, table);
        if (expected == 0) return 0;
        String name = table.getName();
        mover.prepare(to);
        boolean triggers = dialect.hasUserTriggers(to, name);
        String newId = table.getNewIdColumn();
        if (newId != null && table.isNewIdsOnlyWhenShared() && countAll(to, name) == 0) newId = null;
        to.commit();
        long copied = 0;
        // kolom id baru: urut id asal, supaya id baru tetap berurutan sama (mis. nomor versi sinkron)
        String order = table.getNewIdColumn() == null ? "" : " ORDER BY " + dialect.quote(table.getNewIdColumn());
        try (PreparedStatement select = bind(from, "SELECT * FROM " + dialect.quote(name) + where(table) + order, table.getParams())) {
            select.setFetchSize(BATCH);
            try (ResultSet rows = select.executeQuery()) {
                ResultSetMetaData meta = rows.getMetaData();
                List<Integer> columns = new ArrayList<>();
                List<String> names = new ArrayList<>();
                for (int i = 1; i <= meta.getColumnCount(); i++) {
                    String column = meta.getColumnName(i);
                    if (column.equalsIgnoreCase(newId)) continue;
                    columns.add(i);
                    names.add(column);
                }
                try (PreparedStatement insert = to.prepareStatement(insertSql(name, names))) {
                    int pending = 0;
                    while (rows.next()) {
                        if (pending == 0) begin(to, name, triggers);
                        for (int i = 0; i < columns.size(); i++) insert.setObject(i + 1, rows.getObject(columns.get(i)));
                        insert.addBatch();
                        copied++;
                        if (++pending == BATCH) {
                            commit(to, insert, name, triggers);
                            pending = 0;
                        }
                    }
                    if (pending > 0) commit(to, insert, name, triggers);
                }
            }
        }
        mover.prepare(to);
        dialect.advanceSequences(to, name);
        long stored = count(to, table);
        to.commit();
        if (copied != expected || stored != expected) {
            throw new IllegalStateException("jumlah baris tabel " + name + " tidak sama: asal " + expected + ", disalin " + copied
                    + ", tujuan " + stored);
        }
        log.info("tabel {} disalin: {} baris", name, copied);
        return copied;
    }

    /** awal transaksi batch: sesi disiapkan aplikasi, trigger aplikasi dimatikan untuk transaksi ini saja */
    private void begin(Connection to, String table, boolean triggers) throws SQLException {
        mover.prepare(to);
        if (triggers) execute(to, Collections.singletonList(dialect.disableTriggers(table)));
    }

    private void commit(Connection to, PreparedStatement insert, String table, boolean triggers) throws SQLException {
        insert.executeBatch();
        if (triggers) execute(to, Collections.singletonList(dialect.enableTriggers(table)));
        to.commit();
    }

    /** baris tenant yang sudah masuk tujuan dihapus lagi, anak dulu; gagal hapus hanya dicatat */
    private void cleanup(Connection to, List<TenantTable> started, String key) {
        List<TenantTable> reversed = new ArrayList<>(started);
        Collections.reverse(reversed);
        for (TenantTable table : reversed) {
            try {
                delete(to, table, DeleteProgress.NONE, DeleteThrottle.standard());
            } catch (SQLException | RuntimeException e) {
                rollback(to);
                log.error("salinan tenant {} di tabel {} tertinggal di database tujuan: {}", key, table.getName(), e.getMessage());
            }
        }
    }

    // ** satu tabel per batch: transaksi pendek supaya WAL / binlog, replika, dan kunci tidak menumpuk untuk tenant besar
    private long delete(Connection connection, TenantTable table, DeleteProgress progress, DeleteThrottle throttle)
            throws SQLException {
        String sql = dialect.deleteBatch(dialect.quote(table.getName()), table.getWhere());
        long total = 0;
        while (true) {
            int limit = throttle.batch();
            long started = System.nanoTime();
            int deleted;
            try {
                mover.prepare(connection);
                execute(connection, dialect.batchTimeouts(DeleteThrottle.STATEMENT_TIMEOUT, DeleteThrottle.LOCK_TIMEOUT));
                List<Object> params = new ArrayList<>(table.getParams());
                params.add(limit);
                try (PreparedStatement delete = bind(connection, sql, params)) {
                    deleted = delete.executeUpdate();
                }
                connection.commit();
            } catch (SQLException e) {
                rollback(connection);
                if (timedOut(e) && throttle.shrink()) {
                    log.warn("hapus tabel {} melewati batas waktu pada batch {} baris, diperkecil", table.getName(), limit);
                    continue;
                }
                throw e;
            }
            total += deleted;
            boolean finished = deleted < limit;
            progress.deleted(table.getName(), deleted, finished);
            if (finished) return total;
            try {
                throttle.after(Duration.ofNanos(System.nanoTime() - started));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("hapus tabel " + table.getName() + " dihentikan", e);
            }
        }
    }

    /** batas waktu statement / tunggu kunci: PostgreSQL 57014 / 55P03, MariaDB 1969 / 1205 */
    static boolean timedOut(SQLException e) {
        if (e instanceof java.sql.SQLTimeoutException) return true;
        String state = e.getSQLState();
        return "57014".equals(state) || "55P03".equals(state) || e.getErrorCode() == 1969 || e.getErrorCode() == 1205;
    }

    private long count(Connection connection, TenantTable table) throws SQLException {
        try (PreparedStatement statement = bind(connection, "SELECT COUNT(*) FROM " + dialect.quote(table.getName()) + where(table),
                table.getParams()); ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private long countAll(Connection connection, String table) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM " + dialect.quote(table))) {
            rows.next();
            return rows.getLong(1);
        }
    }

    String insertSql(String table, List<String> columns) {
        StringBuilder names = new StringBuilder();
        StringBuilder marks = new StringBuilder();
        for (String column : columns) {
            if (names.length() > 0) {
                names.append(", ");
                marks.append(", ");
            }
            names.append(dialect.quote(column));
            marks.append('?');
        }
        return "INSERT INTO " + dialect.quote(table) + " (" + names + ") VALUES (" + marks + ")";
    }

    static String where(TenantTable table) {
        return table.getWhere() == null ? "" : " WHERE " + table.getWhere();
    }

    /** parameter berurutan; Collection diikat sebagai array varchar koneksi itu */
    static PreparedStatement bind(Connection connection, String sql, List<Object> params) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        try {
            for (int i = 0; i < params.size(); i++) {
                Object value = params.get(i);
                if (value instanceof Collection) {
                    statement.setArray(i + 1, connection.createArrayOf("varchar", ((Collection<?>) value).toArray()));
                } else {
                    statement.setObject(i + 1, value);
                }
            }
            return statement;
        } catch (SQLException | RuntimeException e) {
            statement.close();
            throw e;
        }
    }

    private static void execute(Connection connection, List<String> sql) throws SQLException {
        for (String each : sql) {
            try (Statement statement = connection.createStatement()) {
                statement.execute(each);
            }
        }
    }

    private static void rollback(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException e) {
            log.warn("rollback pindah DB gagal: {}", e.getMessage());
        }
    }
}
