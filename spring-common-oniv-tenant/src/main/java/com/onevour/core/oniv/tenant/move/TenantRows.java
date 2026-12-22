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
import java.util.Arrays;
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
 * Pindah DB online (2.6.0, tenant tetap ACTIVE): {@link #copyOnline} (keyset per chunk, bisa dilanjutkan),
 * {@link #recopy} (salin ulang baris yang berubah), dan {@link #cutover} (tabel tanpa primary key, cocokkan jumlah
 * baris, sequence).
 */
@Slf4j
public class TenantRows {

    /** baris per batch tulis (dan per fetch baca) */
    public static final int BATCH = 500;

    /** baris per chunk keyset salin online: satu transaksi pendek di asal dan di tujuan per chunk */
    public static final int CHUNK = 10_000;

    /** primary key per batch salin ulang perubahan ({@link #recopy}) */
    public static final int RECOPY_BATCH = 500;

    private final DatabaseDialect dialect;

    private final TenantDataMover mover;

    /** baris per chunk keyset; {@link #CHUNK} kecuali di test */
    private final int chunk;

    /** jeda antar percobaan mematikan trigger tujuan yang menunggu kunci; diganti di test */
    private final LockRetry.Sleeper sleeper;

    public TenantRows(DatabaseDialect dialect, TenantDataMover mover) {
        this(dialect, mover, CHUNK);
    }

    TenantRows(DatabaseDialect dialect, TenantDataMover mover, int chunk) {
        this(dialect, mover, chunk, LockRetry.THREAD);
    }

    TenantRows(DatabaseDialect dialect, TenantDataMover mover, int chunk, LockRetry.Sleeper sleeper) {
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.mover = Objects.requireNonNull(mover, "mover");
        this.chunk = chunk;
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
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
                    // ** baca satu batch dulu, baru buka transaksi tujuan: kunci ALTER TABLE tidak ditahan selama membaca asal
                    List<Object[]> batch = new ArrayList<>(BATCH);
                    while (rows.next()) {
                        Object[] values = new Object[columns.size()];
                        for (int i = 0; i < columns.size(); i++) values[i] = rows.getObject(columns.get(i));
                        batch.add(values);
                        copied++;
                        if (batch.size() == BATCH) {
                            write(to, insert, name, triggers, batch);
                            batch.clear();
                        }
                    }
                    if (!batch.isEmpty()) write(to, insert, name, triggers, batch);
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

    /**
     * awal transaksi batch: sesi disiapkan aplikasi, trigger aplikasi dimatikan untuk transaksi ini saja. ALTER TABLE
     * menunggu kunci paling lama {@link LockRetry#LOCK} lalu dicoba lagi: ALTER yang antre di belakang transaksi panjang
     * tenant lain di database tujuan menahan semua penulis tabel itu. Dipanggil tanpa tulisan tujuan yang belum commit.
     */
    private void begin(Connection to, String table, boolean triggers) throws SQLException {
        if (!triggers) {
            mover.prepare(to);
            return;
        }
        LockRetry.run("matikan trigger tabel " + table + " di database tujuan", () -> {
            mover.prepare(to);
            execute(to, dialect.ddlLockTimeout(LockRetry.LOCK));
            execute(to, Collections.singletonList(dialect.disableTriggers(table)));
            execute(to, dialect.resetDdlLockTimeout());
        }, () -> rollback(to), sleeper);
    }

    /** satu batch yang sudah dibaca: transaksi tujuan pendek, hanya selama baris ditulis */
    private void write(Connection to, PreparedStatement insert, String table, boolean triggers, List<Object[]> batch)
            throws SQLException {
        begin(to, table, triggers);
        for (Object[] values : batch) {
            for (int i = 0; i < values.length; i++) insert.setObject(i + 1, values[i]);
            insert.addBatch();
        }
        commit(to, insert, table, triggers);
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

    // ---------------------------------------------------------------- pindah DB online (tenant tetap ACTIVE)

    /** daftar tabel yang disalin (COPY, tanpa {@link TenantTable#removeOnly()}), urut induk dulu; untuk change capture */
    public List<TenantTable> copyTables(DataSource source, RoutedTenant tenant) {
        try (Connection from = source.getConnection()) {
            boolean auto = from.getAutoCommit();
            from.setAutoCommit(false);
            try {
                mover.prepare(from);
                List<TenantTable> tables = new ArrayList<>();
                for (TenantTable table : mover.tables(from, tenant, MovePurpose.COPY)) {
                    if (table.isCopied()) tables.add(table);
                }
                return tables;
            } finally {
                rollback(from);
                from.setAutoCommit(auto);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("daftar tabel tenant " + tenant.getTenantKey() + " gagal dibaca: " + e.getMessage(), e);
        }
    }

    /**
     * Salin awal pindah DB online, selagi tenant tetap ACTIVE (dibaca dan ditulis). Per tabel per chunk {@value #CHUNK}
     * baris urut primary key ({@code WHERE <syarat tenant> AND pk > :last ORDER BY pk LIMIT n}); tiap chunk satu
     * transaksi pendek di asal dan di tujuan, ditulis sebagai upsert ({@link DatabaseDialect#upsert}), lalu
     * {@code last_pk} disimpan ke {@code progress}. Dipanggil lagi setelah terputus = lanjut dari {@code last_pk};
     * tabel yang selesai dilewati. Baris yang berubah selama salin dikejar lewat {@link #recopy}.
     * <p>
     * Panggilan pertama (progres kosong) menyusun rencana: tabel tanpa primary key atau dengan
     * {@link TenantTable#newIds} disalin utuh saat cutover ({@link #cutover}); tujuan yang sudah berisi baris tenant =
     * gagal sebelum ada yang ditulis, kecuali {@link TenantTable#onlyIfTargetEmpty()} (dilewati).
     * Gagal di tengah tidak menghapus apa pun di tujuan: pemanggil yang memutuskan lanjut atau membatalkan.
     *
     * @return jumlah baris yang disalin pada panggilan ini
     */
    public long copyOnline(DataSource source, DataSource target, RoutedTenant tenant, CopyProgress progress) {
        return copyOnline(source, target, tenant, progress, table -> true);
    }

    /**
     * seperti {@link #copyOnline(DataSource, DataSource, RoutedTenant, CopyProgress)}; tabel yang tidak
     * {@code captured} (perubahannya tidak tertangkap) disalin utuh saat cutover. Tabel baru di daftar
     * {@link TenantDataMover} (dibuat di tengah pindah) ditambahkan ke rencana dan disalin.
     */
    public long copyOnline(DataSource source, DataSource target, RoutedTenant tenant, CopyProgress progress,
                           java.util.function.Predicate<TenantTable> captured) {
        String key = tenant.getTenantKey();
        try (Connection from = source.getConnection(); Connection to = target.getConnection()) {
            boolean fromAuto = from.getAutoCommit();
            boolean toAuto = to.getAutoCommit();
            from.setAutoCommit(false);
            to.setAutoCommit(false);
            execute(to, dialect.beforeMove());
            try {
                mover.prepare(from);
                Map<String, TenantTable> tables = byName(mover.tables(from, tenant, MovePurpose.COPY));
                from.commit();
                List<MoveTableProgress> plan = new ArrayList<>(progress.tables());
                List<TenantTable> fresh = unplanned(tables, plan);
                if (!fresh.isEmpty()) plan.addAll(plan(from, to, fresh, key, progress, captured, plan.size()));
                long total = 0;
                for (MoveTableProgress table : plan) {
                    if (table.isDone() || table.getMode() != MoveTableProgress.Mode.KEYSET) continue;
                    total += copyKeyset(from, to, require(tables, table), table, progress);
                }
                log.info("tenant {} disalin keyset: {} baris pada putaran ini, {} tabel", key, total, plan.size());
                return total;
            } catch (SQLException | RuntimeException e) {
                rollback(to);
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
     * Salin ulang baris yang berubah selama salin online: baris dibaca ulang dari asal per {@value #RECOPY_BATCH}
     * primary key lalu di-upsert ke tujuan; primary key yang tidak ada lagi di asal (atau bukan lagi milik tenant)
     * dihapus dari tujuan. Aman diulang. Tabel tanpa primary key / dengan {@link TenantTable#newIds} dilewati (disalin
     * utuh saat cutover).
     *
     * @param pkValues nilai primary key per baris, urut kolom primary key
     * @return jumlah baris yang ditulis atau dihapus di tujuan
     */
    public long recopy(DataSource source, DataSource target, RoutedTenant tenant, String table, List<List<Object>> pkValues) {
        Map<String, List<List<Object>>> changes = new LinkedHashMap<>();
        changes.put(table, pkValues);
        return recopy(source, target, tenant, changes);
    }

    /**
     * {@link #recopy(DataSource, DataSource, RoutedTenant, String, List)} untuk beberapa tabel sekaligus: upsert urut
     * induk dulu, hapus urut anak dulu, supaya foreign key di tujuan tidak dilanggar
     */
    public long recopy(DataSource source, DataSource target, RoutedTenant tenant, Map<String, List<List<Object>>> changes) {
        String key = tenant.getTenantKey();
        if (changes.isEmpty()) return 0;
        try (Connection from = source.getConnection(); Connection to = target.getConnection()) {
            boolean fromAuto = from.getAutoCommit();
            boolean toAuto = to.getAutoCommit();
            from.setAutoCommit(false);
            to.setAutoCommit(false);
            execute(to, dialect.beforeMove());
            try {
                mover.prepare(from);
                List<TenantTable> ordered = new ArrayList<>();
                for (TenantTable table : mover.tables(from, tenant, MovePurpose.COPY)) {
                    if (changes.containsKey(table.getName()) && table.isCopied() && table.getNewIdColumn() == null) ordered.add(table);
                }
                from.commit();
                Map<String, KeyShape> shapes = new LinkedHashMap<>();
                Map<String, List<List<Object>>> missing = new LinkedHashMap<>();
                long touched = 0;
                for (TenantTable table : ordered) {
                    KeyShape shape = shape(from, to, table.getName());
                    if (shape == null) continue;
                    shapes.put(table.getName(), shape);
                    List<List<Object>> keys = distinct(changes.get(table.getName()), shape);
                    List<List<Object>> gone = new ArrayList<>();
                    for (int i = 0; i < keys.size(); i += RECOPY_BATCH) {
                        touched += upsertKeys(from, to, table, shape, keys.subList(i, Math.min(keys.size(), i + RECOPY_BATCH)), gone);
                    }
                    if (!gone.isEmpty()) missing.put(table.getName(), gone);
                }
                List<TenantTable> reversed = new ArrayList<>(ordered);
                Collections.reverse(reversed);
                for (TenantTable table : reversed) {
                    List<List<Object>> gone = missing.get(table.getName());
                    if (gone == null) continue;
                    for (int i = 0; i < gone.size(); i += RECOPY_BATCH) {
                        touched += deleteKeys(to, table, shapes.get(table.getName()), gone.subList(i, Math.min(gone.size(), i + RECOPY_BATCH)));
                    }
                }
                return touched;
            } catch (SQLException | RuntimeException e) {
                rollback(to);
                throw e;
            } finally {
                rollback(from);
                execute(to, dialect.afterMove());
                from.setAutoCommit(fromAuto);
                to.setAutoCommit(toAuto);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("salin ulang perubahan tenant " + key + " gagal: " + e.getMessage(), e);
        }
    }

    /**
     * Cutover pindah DB online, tenant sudah maintenance (tidak ada yang menulis) dan perubahan sudah dikuras: tabel
     * {@link MoveTableProgress.Mode#FULL} disalin utuh (baris tenant di tujuan dihapus dulu, jadi aman diulang), jumlah
     * baris setiap tabel keyset dicocokkan asal vs tujuan, lalu sequence tujuan dinaikkan.
     *
     * @return jumlah baris tabel FULL yang disalin
     */
    public long cutover(DataSource source, DataSource target, RoutedTenant tenant, CopyProgress progress) {
        return cutover(source, target, tenant, progress, CutoverGuard.NONE);
    }

    /** pembatas cutover: tenant maintenance hanya boleh sebentar */
    public interface CutoverGuard {
        CutoverGuard NONE = new CutoverGuard() {
        };

        /** dipanggil di antara langkah; lempar exception = cutover dibatalkan (mis. batas waktu maintenance lewat) */
        default void checkpoint() {
        }

        /** tabel FULL sebesar {@code rows} baris boleh disalin selama maintenance; false = cutover dibatalkan */
        default boolean allowFull(String table, long rows) {
            return true;
        }
    }

    /** seperti {@link #cutover(DataSource, DataSource, RoutedTenant, CopyProgress)} dengan pembatas {@code guard} */
    public long cutover(DataSource source, DataSource target, RoutedTenant tenant, CopyProgress progress, CutoverGuard guard) {
        String key = tenant.getTenantKey();
        try (Connection from = source.getConnection(); Connection to = target.getConnection()) {
            boolean fromAuto = from.getAutoCommit();
            boolean toAuto = to.getAutoCommit();
            from.setAutoCommit(false);
            from.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            to.setAutoCommit(false);
            execute(to, dialect.beforeMove());
            try {
                mover.prepare(from);
                Map<String, TenantTable> tables = byName(mover.tables(from, tenant, MovePurpose.COPY));
                List<MoveTableProgress> plan = progress.tables();
                if (plan.isEmpty()) throw new IllegalStateException("tenant " + key + " belum disalin (progres kosong)");
                long full = 0;
                for (MoveTableProgress table : plan) {
                    if (table.getMode() != MoveTableProgress.Mode.FULL || table.isDone()) continue;
                    guard.checkpoint();
                    TenantTable each = require(tables, table);
                    long rows = count(from, each);
                    if (!guard.allowFull(each.getName(), rows)) {
                        throw new IllegalStateException("tabel " + each.getName() + " terlalu besar untuk disalin utuh saat cutover: "
                                + rows + " baris");
                    }
                    full += copyFull(from, to, each, table, progress, key);
                }
                for (MoveTableProgress table : plan) {
                    if (table.getMode() != MoveTableProgress.Mode.KEYSET) continue;
                    guard.checkpoint();
                    if (!table.isDone()) throw new IllegalStateException("salin keyset tabel " + table.getTableName() + " belum selesai");
                    TenantTable each = require(tables, table);
                    long expected = count(from, each);
                    mover.prepare(to);
                    long stored = count(to, each);
                    if (expected != stored) {
                        throw new IllegalStateException("jumlah baris tabel " + each.getName() + " tidak sama: asal " + expected
                                + ", tujuan " + stored);
                    }
                    dialect.advanceSequences(to, each.getName());
                    to.commit();
                }
                log.info("tenant {} cutover: {} baris tabel tanpa primary key disalin, jumlah baris {} tabel cocok", key, full,
                        plan.size());
                return full;
            } catch (SQLException | RuntimeException e) {
                rollback(to);
                throw e;
            } finally {
                rollback(from);
                execute(to, dialect.resetBatchTimeouts());
                execute(to, dialect.afterMove());
                from.setAutoCommit(fromAuto);
                to.setAutoCommit(toAuto);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("cutover data tenant " + key + " gagal: " + e.getMessage(), e);
        }
    }

    /** tabel yang disalin utuh saat cutover dan jumlah baris tenantnya */
    public static final class FullCopy {
        public static final String NO_PRIMARY_KEY = "NO_PRIMARY_KEY";
        public static final String NEW_IDS = "NEW_IDS";
        public static final String NOT_CAPTURED = "NOT_CAPTURED";
        /** sudah FULL di rencana pindah yang berjalan */
        public static final String PLANNED = "PLANNED";

        private final String table;
        private final String reason;
        private final long rows;

        public FullCopy(String table, String reason, long rows) {
            this.table = table;
            this.reason = reason;
            this.rows = rows;
        }

        public String getTable() {
            return table;
        }

        public String getReason() {
            return reason;
        }

        public long getRows() {
            return rows;
        }

        @Override
        public String toString() {
            return table + "(" + reason + ", " + rows + ")";
        }
    }

    /**
     * Tabel yang akan disalin utuh saat cutover beserta COUNT baris tenant di asal. Hanya membaca: dipakai sebelum
     * pindah online dimulai (belum ada trigger / salinan) dan lagi saat READY.
     *
     * @param only null = susun dari aturan (tanpa primary key, {@link TenantTable#newIds}, tidak tertangkap
     *             {@code captured}); selain itu = hanya tabel bernama ini (tabel FULL di rencana yang berjalan)
     */
    public List<FullCopy> fullCopies(DataSource source, RoutedTenant tenant, java.util.function.Predicate<TenantTable> captured,
                                     java.util.Set<String> only) {
        try (Connection from = source.getConnection()) {
            boolean auto = from.getAutoCommit();
            from.setAutoCommit(false);
            try {
                mover.prepare(from);
                List<FullCopy> result = new ArrayList<>();
                for (TenantTable table : mover.tables(from, tenant, MovePurpose.COPY)) {
                    if (!table.isCopied()) continue;
                    String reason;
                    if (primaryKey(from, table.getName()).isEmpty()) reason = FullCopy.NO_PRIMARY_KEY;
                    else if (table.getNewIdColumn() != null) reason = FullCopy.NEW_IDS;
                    else if (!captured.test(table)) reason = FullCopy.NOT_CAPTURED;
                    else reason = null;
                    if (only != null) {
                        if (!only.contains(table.getName())) continue;
                        if (reason == null) reason = FullCopy.PLANNED;
                    } else if (reason == null) {
                        continue;
                    }
                    result.add(new FullCopy(table.getName(), reason, count(from, table)));
                }
                return result;
            } finally {
                rollback(from);
                from.setAutoCommit(auto);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("tabel salin utuh tenant " + tenant.getTenantKey() + " gagal dihitung: " + e.getMessage(), e);
        }
    }

    /**
     * tabel salin (COPY) yang belum ada di progres: semua tabel pada pindah baru, atau tabel yang dibuat di tengah
     * pindah
     */
    public List<TenantTable> unplanned(DataSource source, RoutedTenant tenant, CopyProgress progress) {
        List<TenantTable> tables = copyTables(source, tenant);
        return unplanned(byName(tables), progress.tables());
    }

    private static List<TenantTable> unplanned(Map<String, TenantTable> tables, List<MoveTableProgress> plan) {
        java.util.Set<String> known = new java.util.HashSet<>();
        for (MoveTableProgress each : plan) known.add(each.getTableName());
        List<TenantTable> fresh = new ArrayList<>();
        for (TenantTable table : tables.values()) {
            if (table.isCopied() && !known.contains(table.getName())) fresh.add(table);
        }
        return fresh;
    }

    /** rencana salin online; semua cek lolos dulu baru progres disimpan */
    private List<MoveTableProgress> plan(Connection from, Connection to, List<TenantTable> tables, String key, CopyProgress progress,
                                         java.util.function.Predicate<TenantTable> captured, int firstOrdinal)
            throws SQLException {
        List<MoveTableProgress> plan = new ArrayList<>();
        List<TenantTable> copied = new ArrayList<>();
        int ordinal = firstOrdinal;
        for (TenantTable table : tables) {
            if (!table.isCopied()) continue;
            mover.prepare(to);
            long existing = count(to, table);
            to.commit();
            MoveTableProgress.Mode mode;
            if (existing > 0) {
                if (!table.isOnlyIfTargetEmpty()) {
                    throw new IllegalStateException("database tujuan sudah berisi " + existing + " baris tenant " + key + " di tabel "
                            + table.getName());
                }
                mode = MoveTableProgress.Mode.SKIPPED;
            } else if (primaryKey(from, table.getName()).isEmpty()) {
                log.warn("tabel {} tanpa primary key: tidak bisa disalin bertahap, disalin utuh saat cutover (tenant maintenance)",
                        table.getName());
                mode = MoveTableProgress.Mode.FULL;
            } else if (table.getNewIdColumn() != null) {
                log.info("tabel {} memakai id baru di tujuan: disalin utuh saat cutover", table.getName());
                mode = MoveTableProgress.Mode.FULL;
            } else if (!captured.test(table)) {
                mover.prepare(from);
                log.warn("tabel {} tidak bisa dikejar perubahannya (syarat tenant bukan kolom langsung): disalin utuh saat cutover, "
                        + "{} baris tenant; tabel ini harus kecil", table.getName(), count(from, table));
                mode = MoveTableProgress.Mode.FULL;
            } else {
                mode = MoveTableProgress.Mode.KEYSET;
            }
            if (mode != MoveTableProgress.Mode.SKIPPED) copied.add(table);
            plan.add(MoveTableProgress.of(table.getName(), ordinal++, mode));
        }
        from.commit();
        mover.prepare(to);
        mover.beforeCopy(from, to, copied);
        to.commit();
        from.commit();
        for (MoveTableProgress table : plan) progress.save(table);
        return plan;
    }

    private long copyKeyset(Connection from, Connection to, TenantTable table, MoveTableProgress progress, CopyProgress store)
            throws SQLException {
        String name = table.getName();
        KeyShape shape = shape(from, to, name);
        if (shape == null) throw new IllegalStateException("tabel " + name + " tidak lagi punya primary key");
        String upsert = dialect.upsert(dialect.quote(name), shape.quotedColumns, shape.quotedKey);
        String order = String.join(", ", shape.quotedKey);
        List<Object> last = progress.getLastPk() == null ? null : shape.coerce(decode(progress.getLastPk()));
        long total = 0;
        try (PreparedStatement insert = to.prepareStatement(upsert)) {
            while (true) {
                String sql = "SELECT * FROM " + dialect.quote(name) + where(table, last == null ? null : dialect.keysetAfter(shape.quotedKey))
                        + " ORDER BY " + order + " LIMIT ?";
                List<Object> after = last == null ? Collections.emptyList() : dialect.keysetParams(last);
                Object[][] tail = {null};
                long rows;
                try {
                    rows = copyChunk(from, to, table, shape, sql, after, insert, tail, false);
                } catch (SQLException e) {
                    if (!foreignKeyMissing(e)) throw e;
                    insert.clearBatch();
                    rollback(to);
                    rollback(from);
                    // ** induk ditulis setelah tabel induk lewat: baris itu (atau induknya) ada di log perubahan dan disusulkan
                    rows = copyChunk(from, to, table, shape, sql, after, insert, tail, true);
                }
                total += rows;
                if (rows > 0) {
                    last = Arrays.asList(tail[0]);
                    progress.setLastPk(encode(last));
                }
                progress.setRowsCopied(progress.getRowsCopied() + rows);
                progress.setDone(rows < chunk);
                store.save(progress);
                if (progress.isDone()) {
                    log.info("tabel {} disalin keyset: {} baris", name, progress.getRowsCopied());
                    return total;
                }
            }
        }
    }

    /**
     * satu chunk keyset: baca dari asal, upsert ke tujuan, commit keduanya. {@code careful} = per baris dengan savepoint;
     * baris yang induknya belum ada di tujuan dilewati
     *
     * @return baris yang dibaca dari asal
     */
    private long copyChunk(Connection from, Connection to, TenantTable table, KeyShape shape, String sql, List<Object> after,
                           PreparedStatement insert, Object[][] tail, boolean careful) throws SQLException {
        String name = table.getName();
        mover.prepare(from);
        // ** chunk dibaca dulu, lalu ditulis per batch dalam transaksi tujuan pendek: kunci ALTER TABLE (trigger tujuan
        // dimatikan) tidak ditahan selama membaca asal. Upsert, jadi batch yang sudah commit aman diulang.
        List<Object[]> buffered = new ArrayList<>();
        long rows = TenantCursor.forEach(from, sql, statement -> {
            int next = bindAll(from, statement, table.getParams(), 0);
            next = bindValues(statement, after, next);
            statement.setInt(next + 1, chunk);
        }, row -> {
            Object[] values = new Object[shape.columns.size()];
            for (int i = 0; i < values.length; i++) values[i] = row.getObject(i + 1);
            tail[0] = shape.keyOf(row);
            buffered.add(values);
        });
        from.commit();
        long[] skipped = {0};
        for (int start = 0; start < buffered.size(); start += BATCH) {
            List<Object[]> batch = buffered.subList(start, Math.min(buffered.size(), start + BATCH));
            begin(to, name, shape.triggers);
            for (Object[] values : batch) {
                for (int i = 0; i < values.length; i++) insert.setObject(i + 1, values[i]);
                if (!careful) {
                    insert.addBatch();
                    continue;
                }
                java.sql.Savepoint savepoint = to.setSavepoint();
                try {
                    insert.executeUpdate();
                    to.releaseSavepoint(savepoint);
                } catch (SQLException e) {
                    if (!foreignKeyMissing(e)) throw e;
                    to.rollback(savepoint);
                    skipped[0]++;
                }
            }
            if (!careful) insert.executeBatch();
            if (shape.triggers) execute(to, Collections.singletonList(dialect.enableTriggers(name)));
            to.commit();
        }
        if (skipped[0] > 0) {
            log.warn("tabel {}: {} baris dilewati karena induknya belum ada di tujuan (ditulis di tengah salin), disusulkan "
                    + "lewat log perubahan", name, skipped[0]);
        }
        return rows;
    }

    /** foreign key ke induk yang belum ada: PostgreSQL / standar 23503, H2 23506 */
    static boolean foreignKeyMissing(SQLException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException) {
                String state = ((SQLException) cause).getSQLState();
                if ("23503".equals(state) || "23506".equals(state)) return true;
                SQLException next = ((SQLException) cause).getNextException();
                if (next != null && next != cause && ("23503".equals(next.getSQLState()) || "23506".equals(next.getSQLState()))) return true;
            }
        }
        return false;
    }

    /** tabel FULL saat cutover: sisa salinan sebelumnya dihapus, lalu disalin utuh dalam snapshot asal */
    private long copyFull(Connection from, Connection to, TenantTable table, MoveTableProgress progress, CopyProgress store, String key)
            throws SQLException {
        if (table.getWhere() == null) {
            mover.prepare(to);
            long existing = count(to, table);
            to.commit();
            if (existing > 0) {
                if (!table.isOnlyIfTargetEmpty()) {
                    throw new IllegalStateException("database tujuan sudah berisi " + existing + " baris tenant " + key + " di tabel "
                            + table.getName());
                }
                progress.setMode(MoveTableProgress.Mode.SKIPPED);
                progress.setDone(true);
                store.save(progress);
                return 0;
            }
        } else {
            delete(to, table, DeleteProgress.NONE, DeleteThrottle.standard());
            execute(to, dialect.resetBatchTimeouts());
        }
        long copied = copyTable(from, to, table);
        progress.setRowsCopied(copied);
        progress.setDone(true);
        store.save(progress);
        return copied;
    }

    /** baca ulang satu batch primary key dari asal dan upsert ke tujuan; yang tidak ditemukan masuk {@code gone} */
    private long upsertKeys(Connection from, Connection to, TenantTable table, KeyShape shape, List<List<Object>> keys,
                            List<List<Object>> gone) throws SQLException {
        String name = table.getName();
        String sql = "SELECT * FROM " + dialect.quote(name) + where(table, shape.match(keys.size()));
        java.util.Set<String> found = new java.util.HashSet<>();
        mover.prepare(from);
        // ** baris dibaca dulu: transaksi tujuan (dan kunci ALTER TABLE) hanya selama menulis
        List<Object[]> buffered = new ArrayList<>();
        long rows = TenantCursor.forEach(from, sql, statement -> {
            int next = bindAll(from, statement, table.getParams(), 0);
            for (List<Object> key : keys) next = bindValues(statement, key, next);
        }, row -> {
            Object[] values = new Object[shape.columns.size()];
            for (int i = 0; i < values.length; i++) values[i] = row.getObject(i + 1);
            buffered.add(values);
            found.add(KeyShape.text(Arrays.asList(shape.keyOf(row))));
        });
        from.commit();
        begin(to, name, shape.triggers);
        try (PreparedStatement insert = to.prepareStatement(dialect.upsert(dialect.quote(name), shape.quotedColumns, shape.quotedKey))) {
            for (Object[] values : buffered) {
                for (int i = 0; i < values.length; i++) insert.setObject(i + 1, values[i]);
                insert.addBatch();
            }
            if (rows > 0) insert.executeBatch();
        }
        if (shape.triggers) execute(to, Collections.singletonList(dialect.enableTriggers(name)));
        to.commit();
        for (List<Object> key : keys) {
            if (!found.contains(KeyShape.text(key))) gone.add(key);
        }
        return rows;
    }

    /** hapus baris tenant dengan primary key {@code keys} dari tujuan (sudah tidak ada di asal) */
    private long deleteKeys(Connection to, TenantTable table, KeyShape shape, List<List<Object>> keys) throws SQLException {
        String name = table.getName();
        String sql = "DELETE FROM " + dialect.quote(name) + where(table, shape.match(keys.size()));
        begin(to, name, shape.triggers);
        int deleted;
        try (PreparedStatement delete = to.prepareStatement(sql)) {
            int next = bindAll(to, delete, table.getParams(), 0);
            for (List<Object> key : keys) next = bindValues(delete, key, next);
            deleted = delete.executeUpdate();
        }
        if (shape.triggers) execute(to, Collections.singletonList(dialect.enableTriggers(name)));
        to.commit();
        return deleted;
    }

    /** primary key unik dan sudah diubah ke tipe kolom, urutan pertama dipertahankan */
    private static List<List<Object>> distinct(List<List<Object>> keys, KeyShape shape) {
        Map<String, List<Object>> unique = new LinkedHashMap<>();
        for (List<Object> key : keys) {
            if (key.size() != shape.key.size()) {
                throw new IllegalArgumentException("primary key " + key + " tidak cocok dengan kolom " + shape.key);
            }
            List<Object> typed = shape.coerce(key);
            unique.putIfAbsent(KeyShape.text(typed), typed);
        }
        return new ArrayList<>(unique.values());
    }

    /** kolom, primary key, dan trigger tabel; null = tanpa primary key */
    private KeyShape shape(Connection from, Connection to, String table) throws SQLException {
        List<String> key = primaryKey(from, table);
        if (key.isEmpty()) return null;
        KeyShape shape = new KeyShape();
        mover.prepare(from);
        try (Statement statement = from.createStatement();
             ResultSet rows = statement.executeQuery("SELECT * FROM " + dialect.quote(table) + " WHERE 1 = 0")) {
            ResultSetMetaData meta = rows.getMetaData();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                shape.columns.add(meta.getColumnName(i));
                shape.quotedColumns.add(dialect.quote(meta.getColumnName(i)));
            }
            for (String column : key) {
                int index = -1;
                for (int i = 0; i < shape.columns.size(); i++) {
                    if (shape.columns.get(i).equalsIgnoreCase(column)) index = i;
                }
                if (index < 0) throw new IllegalStateException("kolom primary key " + column + " tidak ada di tabel " + table);
                shape.key.add(shape.columns.get(index));
                shape.keyIndex.add(index + 1);
                shape.keyTypes.add(meta.getColumnType(index + 1));
                shape.quotedKey.add(shape.quotedColumns.get(index));
            }
        }
        from.commit();
        mover.prepare(to);
        shape.triggers = dialect.hasUserTriggers(to, table);
        to.commit();
        return shape;
    }

    /** kolom primary key tabel urut KEY_SEQ; kosong = tanpa primary key */
    static List<String> primaryKey(Connection connection, String table) throws SQLException {
        java.sql.DatabaseMetaData meta = connection.getMetaData();
        java.util.TreeMap<Short, String> columns = new java.util.TreeMap<>();
        for (String name : new String[]{table, table.toLowerCase(java.util.Locale.ROOT), table.toUpperCase(java.util.Locale.ROOT)}) {
            try (ResultSet keys = meta.getPrimaryKeys(connection.getCatalog(), connection.getSchema(), name)) {
                while (keys.next()) columns.put(keys.getShort("KEY_SEQ"), keys.getString("COLUMN_NAME"));
            }
            if (!columns.isEmpty()) break;
        }
        return new ArrayList<>(columns.values());
    }

    /** ikat nilai primary key: teks untuk kolom bertipe khusus lewat {@link DatabaseDialect#bindText} */
    private int bindValues(PreparedStatement statement, List<Object> values, int offset) throws SQLException {
        for (int i = 0; i < values.size(); i++) {
            Object value = values.get(i);
            if (value instanceof Text) dialect.bindText(statement, offset + i + 1, value.toString());
            else statement.setObject(offset + i + 1, value);
        }
        return offset + values.size();
    }

    private static Map<String, TenantTable> byName(List<TenantTable> tables) {
        Map<String, TenantTable> byName = new LinkedHashMap<>();
        for (TenantTable table : tables) byName.put(table.getName(), table);
        return byName;
    }

    private static TenantTable require(Map<String, TenantTable> tables, MoveTableProgress progress) {
        TenantTable table = tables.get(progress.getTableName());
        if (table == null) {
            throw new IllegalStateException("tabel " + progress.getTableName() + " ada di progres salin tetapi tidak lagi di daftar "
                    + "TenantDataMover");
        }
        return table;
    }

    private static String where(TenantTable table, String extra) {
        String filter = table.getWhere();
        if (filter == null && extra == null) return "";
        if (filter == null) return " WHERE " + extra;
        if (extra == null) return " WHERE " + filter;
        return " WHERE (" + filter + ") AND " + extra;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    /** nilai primary key sebagai JSON array teks (disimpan di last_pk) */
    static String encode(List<Object> values) {
        List<String> text = new ArrayList<>();
        for (Object value : values) text.add(KeyShape.plain(value));
        try {
            return JSON.writeValueAsString(text);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    static List<Object> decode(String json) {
        try {
            String[] values = JSON.readValue(json, String[].class);
            return new ArrayList<>(Arrays.asList((Object[]) values));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("last_pk tidak valid: " + json, e);
        }
    }

    /** nilai teks untuk kolom yang tipenya tidak dikenal: diikat lewat {@link DatabaseDialect#bindText} */
    static final class Text {
        private final String value;

        Text(String value) {
            this.value = value;
        }

        @Override
        public String toString() {
            return value;
        }
    }

    /** kolom dan primary key satu tabel */
    static final class KeyShape {
        final List<String> columns = new ArrayList<>();
        final List<String> quotedColumns = new ArrayList<>();
        final List<String> key = new ArrayList<>();
        final List<String> quotedKey = new ArrayList<>();
        final List<Integer> keyIndex = new ArrayList<>();
        final List<Integer> keyTypes = new ArrayList<>();
        boolean triggers;

        Object[] keyOf(ResultSet row) throws SQLException {
            Object[] values = new Object[keyIndex.size()];
            for (int i = 0; i < values.length; i++) values[i] = row.getObject(keyIndex.get(i));
            return values;
        }

        /** syarat "primary key salah satu dari {@code rows} baris": {@code a IN (?, ..)} atau {@code (a = ? AND b = ?) OR ..} */
        String match(int rows) {
            if (quotedKey.size() == 1) {
                return quotedKey.get(0) + " IN (" + String.join(", ", Collections.nCopies(rows, "?")) + ")";
            }
            StringBuilder one = new StringBuilder("(");
            for (int i = 0; i < quotedKey.size(); i++) {
                if (i > 0) one.append(" AND ");
                one.append(quotedKey.get(i)).append(" = ?");
            }
            one.append(')');
            return "(" + String.join(" OR ", Collections.nCopies(rows, one.toString())) + ")";
        }

        /** teks (last_pk tersimpan, change capture) ke tipe kolom primary key */
        List<Object> coerce(List<Object> values) {
            List<Object> typed = new ArrayList<>();
            for (int i = 0; i < values.size(); i++) typed.add(coerce(values.get(i), keyTypes.get(i)));
            return typed;
        }

        private static Object coerce(Object value, int type) {
            if (!(value instanceof String)) return value;
            String text = (String) value;
            switch (type) {
                case java.sql.Types.BIGINT:
                    return Long.valueOf(text);
                case java.sql.Types.INTEGER:
                case java.sql.Types.SMALLINT:
                case java.sql.Types.TINYINT:
                    return Integer.valueOf(text);
                case java.sql.Types.NUMERIC:
                case java.sql.Types.DECIMAL:
                    return new java.math.BigDecimal(text);
                case java.sql.Types.CHAR:
                case java.sql.Types.VARCHAR:
                case java.sql.Types.NCHAR:
                case java.sql.Types.NVARCHAR:
                case java.sql.Types.LONGVARCHAR:
                case java.sql.Types.LONGNVARCHAR:
                    return text;
                case java.sql.Types.TIMESTAMP:
                    // ** JSON PostgreSQL menulis 2026-01-01T00:00:00
                    return java.sql.Timestamp.valueOf(text.replace('T', ' '));
                case java.sql.Types.DATE:
                    return java.sql.Date.valueOf(text);
                default:
                    // ** uuid, enum, dsb.: engine yang mengubah teks ke tipe kolom
                    return new Text(text);
            }
        }

        /** teks pembanding primary key (baris ditemukan vs diminta) */
        static String text(List<Object> values) {
            StringBuilder text = new StringBuilder();
            for (Object value : values) text.append(plain(value)).append('\u0001');
            return text.toString();
        }

        static String plain(Object value) {
            if (value == null) return null;
            if (value instanceof byte[]) throw new IllegalStateException("primary key biner tidak didukung salin online");
            if (value instanceof java.math.BigDecimal) return ((java.math.BigDecimal) value).stripTrailingZeros().toPlainString();
            return value.toString();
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
            bindAll(connection, statement, params, 0);
            return statement;
        } catch (SQLException | RuntimeException e) {
            statement.close();
            throw e;
        }
    }

    /** ikat {@code params} mulai parameter ke-{@code offset + 1}; @return offset berikutnya */
    static int bindAll(Connection connection, PreparedStatement statement, List<Object> params, int offset) throws SQLException {
        for (int i = 0; i < params.size(); i++) {
            Object value = params.get(i);
            if (value instanceof Collection) {
                statement.setArray(offset + i + 1, connection.createArrayOf("varchar", ((Collection<?>) value).toArray()));
            } else {
                statement.setObject(offset + i + 1, value);
            }
        }
        return offset + params.size();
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
