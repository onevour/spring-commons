package com.onevour.core.oniv.tenant;

import com.onevour.core.oniv.tenant.archive.ArchiveKeys;
import com.onevour.core.oniv.tenant.archive.ArchiveStore;
import com.onevour.core.oniv.tenant.archive.LocalArchiveStorage;
import com.onevour.core.oniv.tenant.archive.TenantArchiver;
import com.onevour.core.oniv.tenant.dialect.DatabaseDialect;
import com.onevour.core.oniv.tenant.move.MovePurpose;
import com.onevour.core.oniv.tenant.move.TenantDataMover;
import com.onevour.core.oniv.tenant.move.TenantRows;
import com.onevour.core.oniv.tenant.move.TenantTable;
import com.onevour.core.oniv.tenant.move.TriggerChangeCapture;
import com.onevour.core.registry.model.RegistryTenant;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * DDL pindah DB online (pasang / lepas trigger di asal, ALTER TABLE .. DISABLE TRIGGER di tujuan) saat tabel dipegang
 * transaksi panjang tenant lain: DDL yang antre menahan semua penulis tabel itu. Penulis tenant lain tidak boleh
 * tertahan lebih dari batas tunggu satu percobaan DDL (2 detik) ditambah toleransi, dan DDL tetap selesai setelah
 * transaksi panjang selesai. Server lewat env ONLINE_MOVE_IT_PG_URL / ONLINE_MOVE_IT_MARIADB_URL (tanpa env = dilewati).
 */
class MoveLockWaitIT {

    private static final String A = "LKA";
    private static final String B = "LKB";
    private static final String C = "LKC";

    /** transaksi panjang tenant B: lebih lama dari satu batas tunggu, lebih pendek dari semua percobaan */
    private static final Duration HOLD = Duration.ofSeconds(8);

    /** penulis tenant lain boleh tertahan paling lama satu batas tunggu DDL (2 dtk) + toleransi */
    private static final long MAX_WRITER_WAIT_MS = 3_500;

    private final List<HikariDataSource> opened = new ArrayList<>();

    @TempDir
    Path archiveFolder;

    static Stream<String> servers() {
        return Stream.of("ONLINE_MOVE_IT_PG_URL", "ONLINE_MOVE_IT_MARIADB_URL");
    }

    @AfterEach
    void close() {
        for (HikariDataSource pool : opened) pool.close();
    }

    @ParameterizedTest
    @MethodSource("servers")
    void shouldNotHoldWritersWhileTriggerInstallWaitsForLongTransaction(String env) throws Exception {
        Fixture f = fixture(env, false);
        TriggerChangeCapture capture = new TriggerChangeCapture(f.dialect);
        TenantTable table = TenantTable.rows("lk_doc", "company_id = ?", A);

        Writer writer = holdThenWrite(f.source, HOLD);
        long started = System.nanoTime();
        int installed = capture.start(f.source, f.source, tenant(), Collections.singletonList(table)).size();
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        writer.stop();

        System.out.println("[" + env + "] pasang trigger " + took + " ms, penulis tertahan maks " + writer.maxWait.get() + " ms");
        assertEquals(1, installed);
        assertNull(writer.error.get());
        assertTrue(writer.maxWait.get() < MAX_WRITER_WAIT_MS, "penulis tertahan " + writer.maxWait.get() + " ms");

        writer = holdThenWrite(f.source, HOLD);
        started = System.nanoTime();
        capture.stop(f.source, f.source, tenant());
        took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        writer.stop();

        System.out.println("[" + env + "] lepas trigger " + took + " ms, penulis tertahan maks " + writer.maxWait.get() + " ms");
        assertEquals(0, capture.installedTriggers(f.source, A));
        assertNull(writer.error.get());
        assertTrue(writer.maxWait.get() < MAX_WRITER_WAIT_MS, "penulis tertahan " + writer.maxWait.get() + " ms");
    }

    /** hanya PostgreSQL: MariaDB tidak mematikan trigger tujuan (hasUserTriggers false) */
    @ParameterizedTest
    @MethodSource("servers")
    void shouldNotHoldTargetWritersWhileCopyDisablesTargetTriggers(String env) throws Exception {
        Fixture f = fixture(env, true);
        assumeTrue(f.postgres, "MariaDB tidak memakai ALTER TABLE .. DISABLE TRIGGER");
        TenantTable table = TenantTable.rows("lk_doc", "company_id = ?", A);
        TenantDataMover mover = new TenantDataMover() {
            @Override
            public List<TenantTable> tables(Connection connection, RoutedTenant tenant, MovePurpose purpose) {
                return Collections.singletonList(table);
            }
        };
        TenantRows rows = new TenantRows(f.dialect, mover);

        Writer writer = holdThenWrite(f.target, HOLD);
        long started = System.nanoTime();
        long copied = rows.copy(f.source, f.target, tenant());
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        writer.stop();

        System.out.println("[" + env + "] salin ke tujuan " + took + " ms, penulis tujuan tertahan maks " + writer.maxWait.get() + " ms");
        assertEquals(SEED, copied);
        assertNull(writer.error.get());
        assertTrue(writer.maxWait.get() < MAX_WRITER_WAIT_MS, "penulis tujuan tertahan " + writer.maxWait.get() + " ms");
    }

    /** hanya PostgreSQL: pulihkan arsip mematikan trigger tujuan per batch, sama seperti salin pindah DB */
    @ParameterizedTest
    @MethodSource("servers")
    void shouldNotHoldTargetWritersWhileRestoreDisablesTargetTriggers(String env) throws Exception {
        Fixture f = fixture(env, true);
        assumeTrue(f.postgres, "MariaDB tidak memakai ALTER TABLE .. DISABLE TRIGGER");
        TenantTable table = TenantTable.rows("lk_doc", "company_id = ?", A);
        TenantDataMover mover = new TenantDataMover() {
            @Override
            public List<TenantTable> tables(Connection connection, RoutedTenant tenant, MovePurpose purpose) {
                return Collections.singletonList(table);
            }
        };
        TenantArchiver archiver = new TenantArchiver(f.dialect, mover, new LocalArchiveStorage(archiveFolder), keys(),
                new ArchiveStore(f.source), "it", Duration.ofDays(1), Clock.systemUTC());
        ArchiveStore.Archive archive = archiver.archive(f.source, tenant(), () -> {
        });

        Writer writer = holdThenWrite(f.target, HOLD);
        long started = System.nanoTime();
        Map<String, Long> restored = archiver.restore(archive.getArchiveId(), f.target, tenant(), null);
        long took = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        writer.stop();

        System.out.println("[" + env + "] pulihkan arsip " + took + " ms, penulis tujuan tertahan maks " + writer.maxWait.get() + " ms");
        assertEquals(Long.valueOf(SEED), restored.get("lk_doc"));
        assertNull(writer.error.get());
        assertTrue(writer.maxWait.get() < MAX_WRITER_WAIT_MS, "penulis tujuan tertahan " + writer.maxWait.get() + " ms");
    }

    // ---------------------------------------------------------------- perlengkapan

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

    private static final int SEED = 1_200;

    private static final class Fixture {
        boolean postgres;
        DatabaseDialect dialect;
        HikariDataSource source;
        HikariDataSource target;
    }

    private Fixture fixture(String env, boolean targetTrigger) throws SQLException {
        String url = System.getenv(env);
        assumeTrue(url != null && !url.isEmpty(), env + " tidak diisi");
        Fixture f = new Fixture();
        f.postgres = url.startsWith("jdbc:postgresql:");
        f.dialect = (f.postgres ? Engine.POSTGRESQL : Engine.MARIADB).getDialect();
        try (HikariDataSource admin = pool(url, null)) {
            for (String name : new String[]{"lk_source", "lk_target"}) recreate(admin, name);
        }
        f.source = open(url, "lk_source");
        f.target = open(url, "lk_target");
        for (DataSource db : new DataSource[]{f.source, f.target}) {
            execute(db, "CREATE TABLE lk_doc (id BIGINT PRIMARY KEY, company_id VARCHAR(20) NOT NULL, v INT)");
        }
        if (targetTrigger && f.postgres) {
            // ** trigger aplikasi di tujuan: salin mematikannya per batch lewat ALTER TABLE
            execute(f.target, "CREATE FUNCTION lk_touch() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN NEW.v := coalesce(NEW.v, 0); "
                    + "RETURN NEW; END $$", "CREATE TRIGGER lk_touch BEFORE INSERT ON lk_doc FOR EACH ROW EXECUTE PROCEDURE lk_touch()");
        }
        try (Connection c = f.source.getConnection();
             PreparedStatement insert = c.prepareStatement("INSERT INTO lk_doc (id, company_id, v) VALUES (?, ?, ?)")) {
            for (int i = 1; i <= SEED; i++) {
                insert.setLong(1, i);
                insert.setString(2, A);
                insert.setInt(3, i);
                insert.addBatch();
            }
            insert.executeBatch();
        }
        return f;
    }

    /**
     * tenant B memegang tabel {@code hold} lalu commit; tenant C menulis terus sampai {@link Writer#stop} dan mencatat
     * tunggu terlama. Kembali setelah transaksi B memegang kunci.
     */
    private Writer holdThenWrite(DataSource db, Duration hold) throws InterruptedException {
        Writer writer = new Writer();
        CountDownLatch locked = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            try (Connection c = db.getConnection()) {
                c.setAutoCommit(false);
                try (PreparedStatement insert = c.prepareStatement("INSERT INTO lk_doc (id, company_id, v) VALUES (?, ?, 0)")) {
                    insert.setLong(1, 900_000_000L + System.nanoTime() % 1_000_000L);
                    insert.setString(2, B);
                    insert.executeUpdate();
                }
                locked.countDown();
                Thread.sleep(hold.toMillis());
                c.commit();
            } catch (Exception e) {
                writer.error.compareAndSet(null, e);
                locked.countDown();
            }
        }, "lk-holder");
        holder.start();
        assertTrue(locked.await(10, TimeUnit.SECONDS));
        Thread thread = new Thread(() -> {
            long id = 800_000_000L + System.nanoTime() % 1_000_000L * 1_000;
            try (Connection c = db.getConnection();
                 PreparedStatement insert = c.prepareStatement("INSERT INTO lk_doc (id, company_id, v) VALUES (?, ?, 0)")) {
                while (!writer.stopped.get()) {
                    long started = System.nanoTime();
                    insert.setLong(1, id++);
                    insert.setString(2, C);
                    insert.executeUpdate();
                    writer.maxWait.accumulateAndGet(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), Math::max);
                    Thread.sleep(50);
                }
            } catch (Exception e) {
                writer.error.compareAndSet(null, e);
            }
        }, "lk-writer");
        writer.threads.add(holder);
        writer.threads.add(thread);
        thread.start();
        Thread.sleep(200);
        return writer;
    }

    private static final class Writer {
        final AtomicLong maxWait = new AtomicLong();
        final AtomicBoolean stopped = new AtomicBoolean();
        final AtomicReference<Exception> error = new AtomicReference<>();
        final List<Thread> threads = new ArrayList<>();

        void stop() throws InterruptedException {
            stopped.set(true);
            for (Thread thread : threads) thread.join(30_000);
        }
    }

    private static RoutedTenant tenant() {
        RegistryTenant registry = new RegistryTenant();
        registry.setTenantKey(A);
        registry.setOnivTenantId("01M9SWEEK98DV3SVT9CEW8FTHT");
        registry.setStatus("ACTIVE");
        return new RoutedTenant(registry, null);
    }

    private static void recreate(HikariDataSource admin, String name) throws SQLException {
        // ** nama database test tetap; perintah dibangun di sini supaya tidak ada nama dari luar
        String remove = new StringBuilder("DROP").append(" DATABASE IF EXISTS ").append(name).toString();
        execute(admin, remove, "CREATE DATABASE " + name);
    }

    private static void execute(DataSource db, String... sql) throws SQLException {
        try (Connection c = db.getConnection(); Statement s = c.createStatement()) {
            for (String each : sql) s.execute(each);
        }
    }

    private HikariDataSource open(String url, String database) {
        HikariDataSource pool = pool(url, database);
        opened.add(pool);
        return pool;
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
        config.setMaximumPoolSize(8);
        config.setConnectionTimeout(5_000);
        return new HikariDataSource(config);
    }
}
