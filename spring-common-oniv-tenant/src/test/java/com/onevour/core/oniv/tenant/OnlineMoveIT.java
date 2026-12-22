package com.onevour.core.oniv.tenant;

import com.onevour.core.oniv.tenant.move.JdbcMoveStore;
import com.onevour.core.oniv.tenant.move.MoveLimits;
import com.onevour.core.oniv.tenant.move.MovePurpose;
import com.onevour.core.oniv.tenant.move.MoveRecord;
import com.onevour.core.oniv.tenant.move.MoveStage;
import com.onevour.core.oniv.tenant.move.MoveTableProgress;
import com.onevour.core.oniv.tenant.move.TenantDataMover;
import com.onevour.core.oniv.tenant.move.TenantMoveService;
import com.onevour.core.oniv.tenant.move.TenantRows;
import com.onevour.core.oniv.tenant.move.TenantTable;
import com.onevour.core.oniv.tenant.move.OnlineMoveNotSuitableException;
import com.onevour.core.oniv.tenant.move.TriggerChangeCapture;
import com.onevour.core.oniv.tenant.provisioning.TenantDatabaseCreator;
import com.onevour.core.oniv.tenant.provisioning.TenantSchema;
import com.onevour.core.registry.model.RegistryMove;
import com.onevour.core.registry.model.RegistryTenant;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Pindah DB online di PostgreSQL dan MariaDB sungguhan, lewat {@link TenantMoveService} lengkap (trigger penangkap,
 * salin keyset, cutover, bersihkan asal). Tenant A pindah dari om_source ke om_target selagi tenant A dan B terus
 * ditulis. URL server lewat env ONLINE_MOVE_IT_PG_URL / ONLINE_MOVE_IT_MARIADB_URL (jdbc url, user boleh membuat
 * database); tanpa env = dilewati. Dijalankan task {@code largeTenantTest}.
 */
class OnlineMoveIT {

    private static final String A = "S001";
    private static final String B = "E002";
    private static final long INITIAL = 4_000;

    private final List<HikariDataSource> opened = new CopyOnWriteArrayList<>();
    private final List<ExecutorService> executors = new CopyOnWriteArrayList<>();
    private final List<TenantMoveService> services = new CopyOnWriteArrayList<>();

    static Stream<String> servers() {
        return Stream.of("ONLINE_MOVE_IT_PG_URL", "ONLINE_MOVE_IT_MARIADB_URL");
    }

    @AfterEach
    void close() {
        services.forEach(TenantMoveService::shutdown);
        executors.forEach(ExecutorService::shutdownNow);
        opened.forEach(HikariDataSource::close);
    }

    // ---------------------------------------------------------------- skenario

    @ParameterizedTest
    @MethodSource("servers")
    void shouldMoveOnlineWhileBothTenantsWriteAndEndEqual(String env) throws Exception {
        Fixture f = fixture(env, new MoveLimits());
        Writer writerA = f.writer(A, 1_000_000_000L);
        Writer writerB = f.writer(B, 2_000_000_000L);

        f.service.move(f.tenant.get(), f.payload(), true);
        await(() -> TenantMoveService.READY.equals(f.status()), Duration.ofSeconds(120), "READY");
        assertThat(f.capture.installedTriggers(f.source, A)).isPositive();

        // oniv: tenant A maintenance (penulis A berhenti), registry MOVING, POST cutover; tenant B tetap menulis
        writerA.stop();
        Map<String, List<String>> expected = f.snapshot(f.source, A);
        f.moving();
        f.service.cutover(f.tenant.get());
        f.switchWhenDone();
        await(() -> f.stage() == MoveStage.DONE, Duration.ofSeconds(120), "DONE");
        writerB.stop();

        assertThat(f.snapshot(f.target, A)).isEqualTo(expected);
        assertThat(f.count(f.source, "om_parent", A)).isZero();
        assertThat(f.count(f.source, "om_parent", B)).isEqualTo(INITIAL + writerB.parents());
        assertThat(f.capture.installedTriggers(f.source, A)).isZero();
        assertThat(f.tableExists(f.source, TriggerChangeCapture.LOG)).isFalse();
        System.out.println("[" + f.engine + "] online move: " + writerA.ops.get() + " operasi A selama salin, "
                + f.record().getRowsCopied() + " baris keyset, " + f.record().getRounds() + " putaran, transaksi dikorbankan A/B "
                + writerA.deadlocks.get() + "/" + writerB.deadlocks.get());
    }

    @ParameterizedTest
    @MethodSource("servers")
    void shouldResumeFromLastPkAfterCrashMidCopy(String env) throws Exception {
        CountDownLatch stuck = new CountDownLatch(1);
        AtomicReference<Thread> victim = new AtomicReference<>();
        AtomicInteger saves = new AtomicInteger();
        Fixture f = fixture(env, new MoveLimits(), store -> new JdbcMoveStore(store) {
            @Override
            public void saveTable(String tenantKey, MoveTableProgress progress) {
                super.saveTable(tenantKey, progress);
                // ** instance pertama "mati" setelah 2 tabel selesai: thread berhenti selamanya, koneksinya ditinggal
                if (Thread.currentThread() == victim.get() && progress.getLastPk() != null && saves.incrementAndGet() == 2) {
                    stuck.countDown();
                    try {
                        Thread.sleep(Long.MAX_VALUE);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("instance mati");
                    }
                }
            }
        });
        ExecutorService first = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "move-pertama");
            thread.setDaemon(true);
            victim.set(thread);
            return thread;
        });
        executors.add(first);
        TenantMoveService dying = f.service(first);
        dying.move(f.tenant.get(), f.payload(), true);
        assertThat(stuck.await(60, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        long before = f.store.tables(A).stream().mapToLong(MoveTableProgress::getRowsCopied).sum();
        // ** instance mati: heartbeat berhenti; instance baru menunggu klaim basi lalu mengambil alih
        dying.shutdown();

        // Act: instance baru start (klaim masih segar = dilewati), cek berkala mengambil alih setelah basi
        f.service.recover();
        await(() -> TenantMoveService.READY.equals(f.status()), Duration.ofSeconds(120), "READY setelah restart");
        long copied = f.record().getRowsCopied();
        f.moving();
        Map<String, List<String>> expected = f.snapshot(f.source, A);
        f.service.cutover(f.tenant.get());
        f.switchWhenDone();
        await(() -> f.stage() == MoveStage.DONE, Duration.ofSeconds(120), "DONE");

        // ** parent dan child (2 x INITIAL) tidak disalin ulang; line (2 x INITIAL baris) dilanjutkan
        assertThat(before).isEqualTo(2 * INITIAL);
        assertThat(copied).isEqualTo(4 * INITIAL);
        assertThat(f.snapshot(f.target, A)).isEqualTo(expected);
        assertThat(f.capture.installedTriggers(f.source, A)).isZero();
    }

    @ParameterizedTest
    @MethodSource("servers")
    void shouldFailAndRemoveTriggersWhenWriterNeverSettles(String env) throws Exception {
        MoveLimits limits = new MoveLimits();
        limits.setReadyPending(1);
        limits.setCatchUpLimit(Duration.ofSeconds(3));
        Fixture f = fixture(env, limits);
        // ** putaran kejar kecil supaya penulis selalu lebih cepat dari salin ulang
        f.capture.setDrainBatch(5);
        Writer flood = f.writer(A, 3_000_000_000L);
        flood.batch = 200;

        f.service.move(f.tenant.get(), f.payload(), true);
        await(() -> f.stage() == MoveStage.FAILED, Duration.ofSeconds(120), "FAILED");
        flood.stop();
        System.out.println("[" + f.engine + "] penulis banjir: " + flood.ops.get() + " transaksi, " + flood.deadlocks.get()
                + " dikorbankan saat trigger dipasang / dilepas");

        assertThat(f.record().getError()).contains("perubahan tidak terkejar");
        assertThat(f.capture.installedTriggers(f.source, A)).isZero();
        assertThat(f.tableExists(f.source, TriggerChangeCapture.LOG)).isFalse();
        assertThat(f.count(f.target, "om_parent", A)).isZero();
        assertThat(f.count(f.source, "om_parent", A)).isEqualTo(INITIAL + flood.parents());
    }

    @ParameterizedTest
    @MethodSource("servers")
    void shouldAbortCutoverOverMaintenanceLimitAndKeepTenantOnSource(String env) throws Exception {
        MoveLimits limits = new MoveLimits();
        limits.setCutoverLimit(Duration.ofMillis(50));
        Fixture f = fixture(env, limits);

        f.service.move(f.tenant.get(), f.payload(), true);
        await(() -> TenantMoveService.READY.equals(f.status()), Duration.ofSeconds(120), "READY");
        f.moving();
        f.service.cutover(f.tenant.get());
        await(() -> f.stage() == MoveStage.FAILED, Duration.ofSeconds(60), "FAILED");

        assertThat(f.record().getError()).contains("batas");
        assertThat(f.status()).isEqualTo(RegistryMove.FAILED);
        assertThat(f.capture.installedTriggers(f.source, A)).isZero();
        assertThat(f.count(f.source, "om_parent", A)).isEqualTo(INITIAL);
        assertThat(f.count(f.target, "om_parent", A)).isZero();
    }

    @ParameterizedTest
    @MethodSource("servers")
    void shouldCaptureAndCopyTableCreatedMidMove(String env) throws Exception {
        Fixture f = fixture(env, new MoveLimits());
        f.service.move(f.tenant.get(), f.payload(), true);
        await(() -> TenantMoveService.READY.equals(f.status()), Duration.ofSeconds(120), "READY");

        // tabel baru (deploy aplikasi) di asal dan tujuan, lalu ditulis
        for (HikariDataSource db : Arrays.asList(f.source, f.target)) {
            execute(db, "CREATE TABLE om_extra (id BIGINT PRIMARY KEY, company_id VARCHAR(20) NOT NULL, note VARCHAR(40))");
        }
        execute(f.source, "INSERT INTO om_extra VALUES (1, 'S001', 'a'), (2, 'S001', 'b'), (3, 'E002', 'lain')");
        f.tables.add(TenantTable.rows("om_extra", "company_id = ?", A));
        await(() -> f.store.tables(A).stream().anyMatch(t -> t.getTableName().equals("om_extra") && t.isDone()),
                Duration.ofSeconds(60), "om_extra disalin");
        execute(f.source, "UPDATE om_extra SET note = 'ubah' WHERE id = 2", "INSERT INTO om_extra VALUES (4, 'S001', 'baru')");
        await(() -> TenantMoveService.READY.equals(f.status()) && f.pending() == 0, Duration.ofSeconds(60), "kejar om_extra");
        f.moving();
        Map<String, List<String>> expected = f.snapshot(f.source, A);
        f.service.cutover(f.tenant.get());
        f.switchWhenDone();
        await(() -> f.stage() == MoveStage.DONE, Duration.ofSeconds(120), "DONE");

        assertThat(f.snapshot(f.target, A)).isEqualTo(expected);
        assertThat(f.count(f.target, "om_extra", A)).isEqualTo(3);
    }

    @ParameterizedTest
    @MethodSource("servers")
    void shouldRefuseOnlineMoveWhenTableWithoutPrimaryKeyIsOverLimit(String env) throws Exception {
        // Arrange: om_note (tanpa primary key) berisi 2 baris tenant A; batas salin utuh 1 baris
        MoveLimits limits = new MoveLimits();
        limits.setFullCopyMaxRows(1);
        Fixture f = fixture(env, limits);

        // Act
        OnlineMoveNotSuitableException e = org.assertj.core.api.Assertions.catchThrowableOfType(
                () -> f.service.move(f.tenant.get(), f.payload(), true), OnlineMoveNotSuitableException.class);

        // Assert: 409, tidak ada catatan pindah, trigger, tabel log, maupun salinan tujuan
        assertThat(e.getStatus()).isEqualTo(409);
        assertThat(e.getEstimate().getOffending()).extracting(TenantRows.FullCopy::getTable, TenantRows.FullCopy::getRows)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("om_note", 2L));
        assertThat(f.store.find(A)).isEmpty();
        assertThat(f.capture.installedTriggers(f.source, A)).isZero();
        assertThat(f.tableExists(f.source, TriggerChangeCapture.LOG)).isFalse();
        assertThat(f.count(f.target, "om_parent", A)).isZero();
    }

    @ParameterizedTest
    @MethodSource("servers")
    void shouldFailCleanlyWhenTargetConnectionDrops(String env) throws Exception {
        AtomicBoolean drop = new AtomicBoolean();
        Fixture f = fixture(env, new MoveLimits(), store -> new JdbcMoveStore(store) {
            @Override
            public void saveTable(String tenantKey, MoveTableProgress progress) {
                super.saveTable(tenantKey, progress);
                // ** jaringan ke node tujuan putus di tengah salin: pool tujuan ditutup
                if (progress.getLastPk() != null && drop.compareAndSet(false, true)) dropTarget.get().run();
            }
        });

        f.service.move(f.tenant.get(), f.payload(), true);
        await(() -> f.stage() == MoveStage.FAILED, Duration.ofSeconds(60), "FAILED");

        assertThat(f.capture.installedTriggers(f.source, A)).isZero();
        assertThat(f.count(f.source, "om_parent", A)).isEqualTo(INITIAL);
        assertThat(f.stage()).isEqualTo(MoveStage.FAILED);
    }

    // ---------------------------------------------------------------- perlengkapan

    private final AtomicReference<Runnable> dropTarget = new AtomicReference<>(() -> { });

    interface StoreFactory {
        JdbcMoveStore create(DataSource main);
    }

    private Fixture fixture(String env, MoveLimits limits) throws SQLException {
        return fixture(env, limits, JdbcMoveStore::new);
    }

    private Fixture fixture(String env, MoveLimits limits, StoreFactory stores) throws SQLException {
        String url = System.getenv(env);
        assumeTrue(url != null && !url.isEmpty(), env + " tidak diisi");
        Fixture f = new Fixture();
        f.url = url;
        f.postgres = url.startsWith("jdbc:postgresql:");
        f.engine = f.postgres ? Engine.POSTGRESQL : Engine.MARIADB;
        limits.setSyncPoll(Duration.ofMillis(100));
        limits.setRecheck(Duration.ofMillis(500));
        limits.setOwnerStale(Duration.ofSeconds(2));
        limits.setOwnerHeartbeat(Duration.ofMillis(200));
        f.limits = limits;
        try (HikariDataSource admin = pool(url, null)) {
            for (String name : new String[]{"om_source", "om_target", "om_main"}) recreate(admin, name);
        }
        f.source = open(url, "om_source");
        f.target = open(url, "om_target");
        HikariDataSource main = open(url, "om_main");
        dropTarget.set(() -> f.target.close());
        schema(f.source, f.postgres);
        schema(f.target, f.postgres);
        seed(f.source, A, 0);
        seed(f.source, B, 100_000_000L);
        f.store = stores.create(main);
        f.capture = new TriggerChangeCapture(f.engine.getDialect());
        f.tables.addAll(Arrays.asList(
                TenantTable.rows("om_parent", "company_id = ?", A),
                TenantTable.rows("om_child", "company_id = ?", A),
                TenantTable.rows("om_line", "company_id = ?", A),
                // ** tanpa primary key: disalin utuh saat cutover
                TenantTable.rows("om_note", "company_id = ?", A)));
        String port = url.replaceAll("^jdbc:[a-z]+://[^:/]+:(\\d+).*$", "$1");
        f.sourcePlacement = new DatabasePlacement("it", "om_source", f.engine, "127.0.0.1", Integer.parseInt(port), Tier.SHARED);
        f.targetPlacement = new DatabasePlacement("it", "om_target", f.engine, "127.0.0.1", Integer.parseInt(port), Tier.DEDICATED);
        f.tenant.set(tenant(f.sourcePlacement, null));
        f.service = f.service(executor("move"));
        return f;
    }

    private ExecutorService executor(String name) {
        ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, name);
            thread.setDaemon(true);
            return thread;
        });
        executors.add(executor);
        return executor;
    }

    final class Fixture {
        String url;
        boolean postgres;
        Engine engine;
        MoveLimits limits;
        HikariDataSource source;
        HikariDataSource target;
        JdbcMoveStore store;
        TriggerChangeCapture capture;
        DatabasePlacement sourcePlacement;
        DatabasePlacement targetPlacement;
        final List<TenantTable> tables = new CopyOnWriteArrayList<>();
        final AtomicReference<RoutedTenant> tenant = new AtomicReference<>();
        TenantMoveService service;

        TenantMoveService service(ExecutorService executor) {
            NodeCatalog catalog = new NodeCatalog(engine, NodeCredentials.local("it", "it"));
            catalog.learn(sourcePlacement);
            catalog.learn(targetPlacement);
            Map<String, DataSource> byName = new ConcurrentHashMap<>();
            byName.put("om_source", source);
            byName.put("om_target", target);
            TenantPools pools = new TenantPools(catalog) {
                @Override
                protected DataSource open(Node node, String database) {
                    return byName.get(database);
                }

                @Override
                protected void release(String nodeKey, DataSource dataSource) {
                }
            };
            TenantRouting routing = mock(TenantRouting.class);
            when(routing.require(anyString())).thenAnswer(i -> tenant.get());
            when(routing.find(anyString())).thenAnswer(i -> Optional.of(tenant.get()));
            when(routing.evict(anyString())).thenAnswer(i -> Optional.of(tenant.get()));
            TenantDataMover mover = new TenantDataMover() {
                @Override
                public List<TenantTable> tables(Connection connection, RoutedTenant t, MovePurpose purpose) {
                    return new ArrayList<>(tables);
                }
            };
            TenantMoveService created = new TenantMoveService(routing, catalog, pools, mock(TenantDatabaseCreator.class),
                    mock(TenantSchema.class), new TenantRows(engine.getDialect(), mover), store, executor,
                    duration -> Thread.sleep(Math.min(duration.toMillis(), 100)), Clock.systemUTC(), capture, limits);
            services.add(created);
            return created;
        }

        Map<String, Object> payload() {
            Map<String, Object> database = new LinkedHashMap<>();
            database.put("key", targetPlacement.getNodeKey());
            database.put("name", targetPlacement.getName());
            database.put("host", targetPlacement.getHost());
            database.put("port", targetPlacement.getPort());
            database.put("tier", "DEDICATED");
            return database;
        }

        /** oniv mencatat MOVING di registry */
        void moving() {
            tenant.set(tenant(sourcePlacement, RegistryMove.MOVING));
        }

        /** oniv mengganti database di registry setelah GET status DONE */
        void switchWhenDone() {
            Thread switcher = new Thread(() -> {
                try {
                    await(() -> RegistryMove.DONE.equals(status()) || stage() == MoveStage.FAILED, Duration.ofSeconds(120), "SWITCHING");
                    if (stage() != MoveStage.FAILED) tenant.set(tenant(targetPlacement, RegistryMove.DONE));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            switcher.setDaemon(true);
            switcher.start();
        }

        MoveRecord record() {
            return store.find(A).orElseThrow();
        }

        MoveStage stage() {
            return store.find(A).map(MoveRecord::getStage).orElse(null);
        }

        String status() {
            return service.status(A).map(s -> s.getMoveStatus()).orElse(null);
        }

        long pending() {
            return capture.pending(source, target, tenant.get());
        }

        Writer writer(String company, long base) {
            Writer writer = new Writer(this, company, base);
            ExecutorService executor = executor("writer-" + company);
            writer.future = executor.submit(writer);
            return writer;
        }

        long count(HikariDataSource db, String table, String company) throws SQLException {
            try (Connection c = db.getConnection(); PreparedStatement s = c.prepareStatement("SELECT COUNT(*) FROM " + table + " WHERE company_id = ?")) {
                s.setString(1, company);
                try (ResultSet r = s.executeQuery()) {
                    r.next();
                    return r.getLong(1);
                }
            }
        }

        boolean tableExists(HikariDataSource db, String table) throws SQLException {
            try (Connection c = db.getConnection(); ResultSet r = c.getMetaData().getTables(c.getCatalog(), c.getSchema(), table, null)) {
                return r.next();
            }
        }

        /** semua baris tenant per tabel sebagai teks, urut */
        Map<String, List<String>> snapshot(HikariDataSource db, String company) throws SQLException {
            Map<String, List<String>> rows = new LinkedHashMap<>();
            for (TenantTable table : tables) {
                List<String> values = new ArrayList<>();
                try (Connection c = db.getConnection();
                     PreparedStatement s = c.prepareStatement("SELECT * FROM " + table.getName() + " WHERE company_id = ?")) {
                    s.setString(1, company);
                    try (ResultSet r = s.executeQuery()) {
                        ResultSetMetaData meta = r.getMetaData();
                        while (r.next()) {
                            StringBuilder row = new StringBuilder();
                            for (int i = 1; i <= meta.getColumnCount(); i++) row.append(r.getString(i)).append('|');
                            values.add(row.toString());
                        }
                    }
                }
                java.util.Collections.sort(values);
                rows.put(table.getName(), values);
            }
            return rows;
        }
    }

    /** penulis tenant: sisip / ubah / hapus acak di semua tabel, satu transaksi per operasi */
    static final class Writer implements Runnable {
        final Fixture f;
        final String company;
        final AtomicLong next;
        final long start;
        final AtomicBoolean running = new AtomicBoolean(true);
        final AtomicLong ops = new AtomicLong();
        final AtomicLong inserted = new AtomicLong();
        final AtomicLong deleted = new AtomicLong();
        /** transaksi yang dikorbankan MariaDB (deadlock metadata lock dengan DDL trigger), diulang seperti aplikasi */
        final AtomicLong deadlocks = new AtomicLong();
        volatile int batch = 1;
        Future<?> future;
        final Random random = new Random(7);

        Writer(Fixture f, String company, long base) {
            this.f = f;
            this.company = company;
            this.next = new AtomicLong(base);
            this.start = base;
        }

        long parents() {
            return inserted.get() - deleted.get();
        }

        void stop() throws Exception {
            running.set(false);
            future.get();
        }

        @Override
        public void run() {
            long seedBase = company.equals(A) ? 0 : 100_000_000L;
            while (running.get()) {
                long added = 0;
                long removed = 0;
                try (Connection c = f.source.getConnection()) {
                    c.setAutoCommit(false);
                    int op = batch > 1 ? 0 : random.nextInt(4);
                    if (op == 0) {
                        for (int i = 0; i < batch; i++) {
                            long id = next.incrementAndGet();
                            update(c, "INSERT INTO om_parent (id, company_id, name, amount) VALUES (?, ?, 'baru', 1)", id, company);
                            update(c, "INSERT INTO om_child (id, company_id, parent_id, note) VALUES (?, ?, ?, 'anak')", id, company, id);
                            added++;
                        }
                    } else if (op == 1) {
                        long id = seedBase + 1 + random.nextInt((int) INITIAL);
                        update(c, "UPDATE om_parent SET name = ?, amount = amount + 1 WHERE id = ? AND company_id = ?", "u" + ops.get(), id, company);
                    } else if (op == 2) {
                        long id = seedBase + 1 + random.nextInt((int) INITIAL);
                        update(c, "UPDATE om_line SET qty = qty + 1 WHERE doc = ? AND company_id = ?", id, company);
                    } else {
                        // ** hanya baris sisipan penulis ini (baris awal tetap ada)
                        long id = next.get() - random.nextInt(5);
                        if (id > start) {
                            update(c, "DELETE FROM om_child WHERE id = ? AND company_id = ?", id, company);
                            if (update(c, "DELETE FROM om_parent WHERE id = ? AND company_id = ?", id, company) == 1) removed++;
                        }
                    }
                    try {
                        c.commit();
                    } catch (SQLException e) {
                        c.rollback();
                        throw e;
                    }
                    inserted.addAndGet(added);
                    deleted.addAndGet(removed);
                    ops.incrementAndGet();
                } catch (java.sql.SQLTransactionRollbackException e) {
                    // ** id sisipan yang batal dilewati saja (tidak dipakai ulang)
                    deadlocks.incrementAndGet();
                } catch (SQLException e) {
                    throw new IllegalStateException(e);
                }
            }
        }

        private static int update(Connection c, String sql, Object... params) throws SQLException {
            try (PreparedStatement s = c.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) s.setObject(i + 1, params[i]);
                return s.executeUpdate();
            }
        }
    }

    // ---------------------------------------------------------------- data

    private static void schema(HikariDataSource db, boolean postgres) throws SQLException {
        execute(db,
                "CREATE TABLE om_parent (id BIGINT PRIMARY KEY, company_id VARCHAR(20) NOT NULL, name VARCHAR(60), amount DECIMAL(18, 2))",
                "CREATE INDEX ix_om_parent_company ON om_parent (company_id, id)",
                "CREATE TABLE om_child (id BIGINT PRIMARY KEY, company_id VARCHAR(20) NOT NULL, parent_id BIGINT NOT NULL "
                        + "REFERENCES om_parent (id), note VARCHAR(60))",
                "CREATE INDEX ix_om_child_company ON om_child (company_id)",
                "CREATE TABLE om_line (doc BIGINT NOT NULL, no INT NOT NULL, company_id VARCHAR(20) NOT NULL, qty INT, PRIMARY KEY (doc, no))",
                "CREATE INDEX ix_om_line_company ON om_line (company_id)",
                "CREATE TABLE om_note (company_id VARCHAR(20) NOT NULL, text VARCHAR(60))",
                "CREATE INDEX ix_om_note_company ON om_note (company_id)");
    }

    private static void seed(HikariDataSource db, String company, long base) throws SQLException {
        try (Connection c = db.getConnection()) {
            c.setAutoCommit(false);
            try (PreparedStatement parent = c.prepareStatement("INSERT INTO om_parent VALUES (?, ?, ?, ?)");
                 PreparedStatement child = c.prepareStatement("INSERT INTO om_child VALUES (?, ?, ?, ?)");
                 PreparedStatement line = c.prepareStatement("INSERT INTO om_line VALUES (?, ?, ?, ?)")) {
                for (long i = 1; i <= INITIAL; i++) {
                    parent.setLong(1, base + i);
                    parent.setString(2, company);
                    parent.setString(3, "p" + i);
                    parent.setBigDecimal(4, java.math.BigDecimal.valueOf(i, 2));
                    parent.addBatch();
                    child.setLong(1, base + i);
                    child.setString(2, company);
                    child.setLong(3, base + i);
                    child.setString(4, "c" + i);
                    child.addBatch();
                    for (int n = 1; n <= 2; n++) {
                        line.setLong(1, base + i);
                        line.setInt(2, n);
                        line.setString(3, company);
                        line.setInt(4, n);
                        line.addBatch();
                    }
                }
                parent.executeBatch();
                child.executeBatch();
                line.executeBatch();
            }
            c.commit();
        }
        execute(db, "INSERT INTO om_note VALUES ('" + company + "', 'catatan 1'), ('" + company + "', 'catatan 2')");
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

    private static void await(BooleanSupplier condition, Duration timeout, String what) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) throw new AssertionError("tidak tercapai dalam " + timeout.getSeconds() + " dtk: " + what);
            Thread.sleep(100);
        }
    }

    private static RoutedTenant tenant(DatabasePlacement placement, String moveStatus) {
        RegistryTenant registry = new RegistryTenant();
        registry.setTenantKey(A);
        registry.setStatus("ACTIVE");
        if (moveStatus != null) {
            RegistryMove move = new RegistryMove();
            move.setStatus(moveStatus);
            registry.setMove(move);
        }
        return new RoutedTenant(registry, placement);
    }
}
