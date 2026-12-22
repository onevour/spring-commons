package com.onevour.core.oniv.tenant;

import com.onevour.core.oniv.tenant.archive.ArchiveKeys;
import com.onevour.core.oniv.tenant.archive.ArchiveStore;
import com.onevour.core.oniv.tenant.archive.LocalArchiveStorage;
import com.onevour.core.oniv.tenant.archive.TenantArchiver;
import com.onevour.core.oniv.tenant.dialect.DatabaseDialect;
import com.onevour.core.oniv.tenant.move.DeleteProgress;
import com.onevour.core.oniv.tenant.move.DeleteThrottle;
import com.onevour.core.oniv.tenant.move.MovePurpose;
import com.onevour.core.oniv.tenant.move.TenantDataMover;
import com.onevour.core.oniv.tenant.move.TenantRows;
import com.onevour.core.oniv.tenant.move.TenantTable;
import com.onevour.core.oniv.tenant.move.TenantTables;
import com.onevour.core.registry.model.RegistryTenant;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Tenant besar di PostgreSQL dan MariaDB sungguhan: tenant A ~5 juta baris dan tenant B yang terus dipakai di database
 * bersama yang sama. Dijalankan task {@code largeTenantTest} dengan heap 256 MB: arsip, salin pindah DB, dan purge yang
 * memuat semua baris ke memori gagal OutOfMemoryError.
 * <p>
 * URL server lewat env LARGE_TENANT_IT_PG_URL / LARGE_TENANT_IT_MARIADB_URL (jdbc url ke database apa pun, user boleh
 * membuat database); tanpa env = dilewati. Jumlah baris lewat env LARGE_TENANT_ROWS (baku 5.000.000).
 */
class LargeTenantIT {

    private static final String A = "S001";
    private static final String B = "E002";
    private static final String C = "C003";

    @TempDir
    Path archiveFolder;

    static Stream<String> servers() {
        return Stream.of("LARGE_TENANT_IT_PG_URL", "LARGE_TENANT_IT_MARIADB_URL");
    }

    @ParameterizedTest
    @MethodSource("servers")
    void shouldArchiveMoveAndPurgeLargeTenantInLowMemoryWhileOtherTenantKeepsWorking(String env) throws Exception {
        String url = System.getenv(env);
        assumeTrue(url != null && !url.isEmpty(), env + " tidak diisi");
        boolean postgres = url.startsWith("jdbc:postgresql:");
        Engine engine = postgres ? Engine.POSTGRESQL : Engine.MARIADB;
        DatabaseDialect dialect = engine.getDialect();
        long total = Long.parseLong(System.getenv().getOrDefault("LARGE_TENANT_ROWS", "5000000"));
        long parents = total * 6 / 10;
        long children = total - parents - total / 50;
        long logs = total / 50;

        try (HikariDataSource admin = pool(url, null)) {
            recreate(admin, postgres, "lt_source");
            recreate(admin, postgres, "lt_target");
        }
        try (HikariDataSource source = pool(url, "lt_source"); HikariDataSource target = pool(url, "lt_target")) {
            schema(source, postgres);
            schema(target, postgres);
            long started = System.nanoTime();
            fill(source, postgres, A, 0, parents, children, logs);
            fill(source, postgres, B, 100_000_000L, 200_000, 200_000, 4_000);
            fill(source, postgres, C, 200_000_000L, 200_000, 200_000, 4_000);
            log(engine, "isi " + (parents + children + logs) + " baris tenant A", started);

            List<TenantTable> tables = Arrays.asList(
                    TenantTable.rows("lt_parent", "company_id = ?", A),
                    TenantTable.rows("lt_child", "company_id = ?", A),
                    TenantTable.rows("lt_log", "company_id = ?", A));
            TenantDataMover mover = new TenantDataMover() {
                @Override
                public List<TenantTable> tables(Connection connection, RoutedTenant tenant, MovePurpose purpose) {
                    return tables;
                }
            };
            RoutedTenant tenant = tenant(A);
            try (Connection c = source.getConnection()) {
                assertThat(TenantTables.missingTenantIndex(c, tables)).isEmpty();
            }

            // arsip: per chunk keyset (parent, child) dan satu cursor (log tanpa primary key), terenkripsi, dibaca ulang
            started = System.nanoTime();
            TenantArchiver archiver = new TenantArchiver(dialect, mover, new LocalArchiveStorage(archiveFolder), keys(),
                    new ArchiveStore(target), "it", Duration.ofDays(30), Clock.systemUTC());
            ArchiveStore.Archive archive = archiver.archive(source, tenant, () -> {
            });
            log(engine, "arsip " + archive.getRowsTotal() + " baris", started);
            assertThat(archive.getRowsTotal()).isEqualTo(parents + children + logs);

            // salin pindah DB (cara 2.4: satu snapshot, fetch 500) tetap streaming
            started = System.nanoTime();
            long copied = new TenantRows(dialect, mover).copy(source, target, tenant);
            log(engine, "salin " + copied + " baris", started);
            assertThat(copied).isEqualTo(parents + children + logs);

            // pindah online 2.6.0: trigger + salin keyset + kejar + cutover, selagi tenant B dan C terus ditulis
            new TenantRows(dialect, mover).remove(target, tenant);
            long onlineB = onlineMove(engine, dialect, mover, source, target, tenant, tables, parents, children, logs);

            // purge bertahap sambil tenant B dibaca dan ditulis
            Latency baseline = new Latency();
            long before = p95(source, baseline, 200);
            Latency during = new Latency();
            AtomicBoolean running = new AtomicBoolean(true);
            ExecutorService other = Executors.newSingleThreadExecutor();
            Future<?> writer = other.submit(() -> useTenantB(source, running, during));
            AtomicLong batches = new AtomicLong();
            AtomicLong slowest = new AtomicLong();
            long[] last = {System.nanoTime()};
            DeleteProgress progress = new DeleteProgress() {
                @Override
                public void deleted(String table, long rows, boolean finished) {
                    long now = System.nanoTime();
                    slowest.accumulateAndGet(now - last[0], Math::max);
                    last[0] = now;
                    batches.incrementAndGet();
                }
            };
            started = System.nanoTime();
            java.util.Map<String, Long> deleted = new TenantRows(dialect, mover).purge(source, tenant, progress, DeleteThrottle.standard());
            log(engine, "purge " + deleted + " dalam " + batches.get() + " batch, batch terlama "
                    + Duration.ofNanos(slowest.get()).toMillis() + " ms", started);
            running.set(false);
            writer.get();
            other.shutdown();
            long p95During = during.p95();
            System.out.println("[" + engine + "] query tenant B p95 sebelum " + Duration.ofNanos(before).toMillis() + " ms, selama purge "
                    + Duration.ofNanos(p95During).toMillis() + " ms (" + during.count() + " query)");

            assertThat(count(source, "lt_parent", A) + count(source, "lt_child", A) + count(source, "lt_log", A)).isZero();
            assertThat(count(source, "lt_parent", B)).isEqualTo(200_000 + onlineB + baseline.inserted() + during.inserted());
            assertThat(count(source, "lt_child", B)).isEqualTo(200_000);
            // ** tiap batch transaksi pendek (termasuk jeda 100 ms antar batch)
            assertThat(Duration.ofNanos(slowest.get())).isLessThan(Duration.ofSeconds(15));
            assertThat(batches.get()).isGreaterThan(total / DeleteThrottle.MAX_BATCH);
        }
    }

    /**
     * pindah online A, p95 query B dan C sebelum / selama
     *
     * @return baris tenant B yang disisipkan selama langkah ini
     */
    private static long onlineMove(Engine engine, DatabaseDialect dialect, TenantDataMover mover, HikariDataSource source,
                                   HikariDataSource target, RoutedTenant tenant, List<TenantTable> tables, long parents, long children,
                                   long logs) throws Exception {
        Latency baseB = new Latency();
        Latency baseC = new Latency();
        long beforeB = p95(source, baseB, 200, B);
        long beforeC = p95(source, baseC, 200, C);
        Latency duringB = new Latency();
        Latency duringC = new Latency();
        AtomicBoolean running = new AtomicBoolean(true);
        ExecutorService others = Executors.newFixedThreadPool(2);
        Future<?> writerB = others.submit(() -> useTenant(source, B, running, duringB));
        Future<?> writerC = others.submit(() -> useTenant(source, C, running, duringC));
        long started = System.nanoTime();
        TenantRows rows = new TenantRows(dialect, mover);
        com.onevour.core.oniv.tenant.move.TriggerChangeCapture capture = new com.onevour.core.oniv.tenant.move.TriggerChangeCapture(dialect);
        java.util.Map<String, com.onevour.core.oniv.tenant.move.MoveTableProgress> saved = new java.util.concurrent.ConcurrentHashMap<>();
        com.onevour.core.oniv.tenant.move.CopyProgress progress = new com.onevour.core.oniv.tenant.move.CopyProgress() {
            @Override
            public List<com.onevour.core.oniv.tenant.move.MoveTableProgress> tables() {
                List<com.onevour.core.oniv.tenant.move.MoveTableProgress> list = new ArrayList<>(saved.values());
                list.sort(java.util.Comparator.comparingInt(com.onevour.core.oniv.tenant.move.MoveTableProgress::getOrdinal));
                return list;
            }

            @Override
            public void save(com.onevour.core.oniv.tenant.move.MoveTableProgress each) {
                saved.put(each.getTableName(), each);
            }
        };
        try {
            capture.start(source, target, tenant, tables);
            long copied = rows.copyOnline(source, target, tenant, progress, capture::captures);
            capture.copied(source, target, tenant);
            log(engine, "salin online keyset " + copied + " baris", started);
            assertThat(capture.awaitCaughtUp(source, target, tenant, changes -> rows.recopy(source, target, tenant, changes),
                    Duration.ofMinutes(5))).isTrue();
            long full = rows.cutover(source, target, tenant, progress);
            log(engine, "pindah online selesai (cutover " + full + " baris tanpa primary key)", started);
        } finally {
            capture.stop(source, target, tenant);
            running.set(false);
            writerB.get();
            writerC.get();
            others.shutdown();
        }
        System.out.println("[" + engine + "] pindah online: p95 tenant B sebelum " + Duration.ofNanos(beforeB).toMillis() + " ms, selama "
                + Duration.ofNanos(duringB.p95()).toMillis() + " ms (" + duringB.count() + " query); tenant C sebelum "
                + Duration.ofNanos(beforeC).toMillis() + " ms, selama " + Duration.ofNanos(duringC.p95()).toMillis() + " ms ("
                + duringC.count() + " query)");
        assertThat(count(target, "lt_parent", A)).isEqualTo(parents);
        assertThat(count(target, "lt_child", A)).isEqualTo(children);
        assertThat(count(target, "lt_log", A)).isEqualTo(logs);
        assertThat(count(target, "lt_parent", B)).isZero();
        assertThat(capture.installedTriggers(source, A)).isZero();
        return baseB.inserted() + duringB.inserted();
    }

    // ---------------------------------------------------------------- tenant B tetap dipakai

    private static final class Latency {
        private final List<Long> samples = Collections.synchronizedList(new ArrayList<>());
        private final AtomicLong inserted = new AtomicLong();

        long p95() {
            List<Long> sorted = new ArrayList<>(samples);
            if (sorted.isEmpty()) return 0;
            Collections.sort(sorted);
            return sorted.get((int) Math.min(sorted.size() - 1, Math.round(sorted.size() * 0.95)));
        }

        int count() {
            return samples.size();
        }

        long inserted() {
            return inserted.get();
        }
    }

    /** id baris baru tenant B, bersama untuk pengukuran sebelum dan selama purge */
    private static final AtomicLong NEXT_ID = new AtomicLong(900_000_000L);

    private static void useTenantB(HikariDataSource db, AtomicBoolean running, Latency latency) {
        useTenant(db, B, running, latency);
    }

    private static void useTenant(HikariDataSource db, String company, AtomicBoolean running, Latency latency) {
        long base = B.equals(company) ? 100_000_000L : 200_000_000L;
        while (running.get()) {
            long id = NEXT_ID.incrementAndGet();
            long started = System.nanoTime();
            try (Connection c = db.getConnection()) {
                try (PreparedStatement read = c.prepareStatement("SELECT SUM(amount) FROM lt_parent WHERE company_id = ? AND id BETWEEN ? AND ?")) {
                    read.setString(1, company);
                    long from = base + (id % 190_000);
                    read.setLong(2, from);
                    read.setLong(3, from + 1_000);
                    read.executeQuery().close();
                }
                try (PreparedStatement write = c.prepareStatement("INSERT INTO lt_parent (id, company_id, name, amount, created, payload) "
                        + "VALUES (?, ?, 'baru', 1, CURRENT_TIMESTAMP, 'x')")) {
                    write.setLong(1, id);
                    write.setString(2, company);
                    write.executeUpdate();
                    latency.inserted.incrementAndGet();
                }
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
            latency.samples.add(System.nanoTime() - started);
        }
    }

    private static long p95(HikariDataSource db, Latency latency, int samples) {
        return p95(db, latency, samples, B);
    }

    private static long p95(HikariDataSource db, Latency latency, int samples, String company) {
        AtomicBoolean running = new AtomicBoolean(true);
        Thread stopper = new Thread(() -> {
            while (latency.count() < samples) Thread.onSpinWait();
            running.set(false);
        });
        stopper.start();
        useTenant(db, company, running, latency);
        return latency.p95();
    }

    // ---------------------------------------------------------------- data

    private static void schema(HikariDataSource db, boolean postgres) throws SQLException {
        String ts = postgres ? "TIMESTAMP" : "DATETIME";
        execute(db,
                "CREATE TABLE lt_parent (id BIGINT PRIMARY KEY, company_id VARCHAR(20) NOT NULL, name VARCHAR(60), "
                        + "amount DECIMAL(18, 2), created " + ts + ", payload VARCHAR(200))",
                "CREATE INDEX ix_lt_parent_company ON lt_parent (company_id, id)",
                "CREATE TABLE lt_child (id BIGINT PRIMARY KEY, company_id VARCHAR(20) NOT NULL, parent_id BIGINT, note VARCHAR(100))",
                "CREATE INDEX ix_lt_child_company ON lt_child (company_id)",
                "CREATE TABLE lt_log (company_id VARCHAR(20) NOT NULL, text VARCHAR(100))",
                "CREATE INDEX ix_lt_log_company ON lt_log (company_id)");
    }

    private static void fill(HikariDataSource db, boolean postgres, String company, long base, long parents, long children, long logs)
            throws SQLException {
        String c = "'" + company + "'";
        if (postgres) {
            execute(db,
                    "INSERT INTO lt_parent SELECT " + base + " + g, " + c + ", 'nama ' || g, g / 7.0, TIMESTAMP '2026-01-01' + g * INTERVAL '1 second', "
                            + "repeat('p', 120) FROM generate_series(1, " + parents + ") g",
                    "INSERT INTO lt_child SELECT " + base + " + g, " + c + ", " + base + " + 1 + g % " + parents + ", 'catatan ' || g "
                            + "FROM generate_series(1, " + children + ") g",
                    "INSERT INTO lt_log SELECT " + c + ", 'log ' || g FROM generate_series(1, " + logs + ") g",
                    "ANALYZE");
        } else {
            execute(db,
                    "INSERT INTO lt_parent SELECT " + base + " + seq, " + c + ", CONCAT('nama ', seq), seq / 7.0, "
                            + "TIMESTAMP '2026-01-01 00:00:00' + INTERVAL seq SECOND, REPEAT('p', 120) FROM seq_1_to_" + parents,
                    "INSERT INTO lt_child SELECT " + base + " + seq, " + c + ", " + base + " + 1 + seq % " + parents + ", CONCAT('catatan ', seq) "
                            + "FROM seq_1_to_" + children,
                    "INSERT INTO lt_log SELECT " + c + ", CONCAT('log ', seq) FROM seq_1_to_" + logs,
                    "ANALYZE TABLE lt_parent, lt_child, lt_log");
        }
    }

    private static void recreate(HikariDataSource admin, boolean postgres, String name) throws SQLException {
        // ** nama database test tetap; perintah dibangun di sini supaya tidak ada nama dari luar
        String remove = new StringBuilder("DROP").append(" DATABASE IF EXISTS ").append(name).toString();
        execute(admin, remove, "CREATE DATABASE " + name);
    }

    private static long count(HikariDataSource db, String table, String company) throws SQLException {
        try (Connection c = db.getConnection(); PreparedStatement s = c.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE company_id = ?")) {
            s.setString(1, company);
            try (ResultSet r = s.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    private static void execute(HikariDataSource db, String... sql) throws SQLException {
        try (Connection c = db.getConnection(); Statement s = c.createStatement()) {
            for (String each : sql) s.execute(each);
        }
    }

    private static HikariDataSource pool(String url, String database) {
        HikariConfig config = new HikariConfig();
        String jdbc = url;
        if (database != null) {
            int query = url.indexOf('?');
            String base = query < 0 ? url : url.substring(0, query);
            String params = query < 0 ? "" : url.substring(query);
            jdbc = base.substring(0, base.lastIndexOf('/') + 1) + database + params;
        }
        config.setJdbcUrl(jdbc);
        config.setMaximumPoolSize(4);
        return new HikariDataSource(config);
    }

    private static void log(Engine engine, String what, long started) {
        System.out.println("[" + engine + "] " + what + ": " + Duration.ofNanos(System.nanoTime() - started).toSeconds() + " dtk");
    }

    private static ArchiveKeys keys() {
        return new ArchiveKeys() {
            @Override
            public DataKey generate() {
                byte[] key = new byte[32];
                new java.security.SecureRandom().nextBytes(key);
                return new DataKey(key, Base64.getEncoder().encodeToString(key));
            }

            @Override
            public byte[] unwrap(String wrapped) {
                return Base64.getDecoder().decode(wrapped);
            }
        };
    }

    private static RoutedTenant tenant(String key) {
        RegistryTenant tenant = new RegistryTenant();
        tenant.setTenantKey(key);
        tenant.setOnivTenantId("01M9SWEEK98DV3SVT9CEW8FTHT");
        tenant.setStatus("SUSPENDED");
        return new RoutedTenant(tenant, null);
    }
}
