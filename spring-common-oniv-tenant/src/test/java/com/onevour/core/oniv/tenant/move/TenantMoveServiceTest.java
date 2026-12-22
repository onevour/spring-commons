package com.onevour.core.oniv.tenant.move;

import com.onevour.core.oniv.tenant.DatabasePlacement;
import com.onevour.core.oniv.tenant.Engine;
import com.onevour.core.oniv.tenant.NodeCatalog;
import com.onevour.core.oniv.tenant.NodeCredentials;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantPools;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.provisioning.TenantDatabaseCreator;
import com.onevour.core.oniv.tenant.provisioning.TenantSchema;
import com.onevour.core.registry.model.RegistryMove;
import com.onevour.core.registry.model.RegistryTenant;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TenantMoveServiceTest {

    private final TenantRouting routing = mock(TenantRouting.class);
    private final NodeCatalog catalog = new NodeCatalog(Engine.MARIADB, NodeCredentials.local("dev", "dev"));
    private final TenantDatabaseCreator creator = mock(TenantDatabaseCreator.class);
    private final TenantSchema schema = mock(TenantSchema.class);
    private final List<String> events = new ArrayList<>();
    private final Map<String, DataSource> sources = new HashMap<>();
    private final InMemoryStore store = new InMemoryStore();

    private final TenantPools pools = new TenantPools(catalog) {
        @Override
        protected DataSource open(com.onevour.core.oniv.tenant.Node node, String database) {
            DataSource dataSource = mock(DataSource.class);
            sources.put(node.getKey() + "/" + database, dataSource);
            return dataSource;
        }

        @Override
        protected void release(String nodeKey, DataSource dataSource) {
        }
    };

    private final TenantRows mover = new TenantRows(Engine.MARIADB.getDialect(), new TenantDataMover() {
    }) {
        @Override
        public long copy(DataSource source, DataSource target, RoutedTenant tenant) {
            events.add("copy " + name(source) + " -> " + name(target));
            return 0;
        }

        @Override
        public long remove(DataSource dataSource, RoutedTenant tenant) {
            events.add("remove " + name(dataSource));
            return 0;
        }
    };

    private final TenantMoveService service = new TenantMoveService(routing, catalog, pools, creator, schema, mover, store,
            Runnable::run, duration -> { }, Clock.fixed(Instant.ofEpochMilli(1000), ZoneOffset.UTC));

    private final DatabasePlacement source = new DatabasePlacement("n1-shared", "csa_shared", Engine.MARIADB, "h1", 3306, null);
    private final DatabasePlacement target = new DatabasePlacement("n2-dedicated", "csa_4_a", Engine.MARIADB, "h2", 3306, null);

    private String name(DataSource dataSource) {
        return sources.entrySet().stream().filter(e -> e.getValue() == dataSource).map(Map.Entry::getKey)
                .collect(Collectors.joining());
    }

    private static Map<String, Object> payload(DatabasePlacement placement) {
        Map<String, Object> database = new LinkedHashMap<>();
        database.put("key", placement.getNodeKey());
        database.put("name", placement.getName());
        database.put("host", placement.getHost());
        database.put("port", placement.getPort());
        database.put("tier", "DEDICATED");
        return database;
    }

    private static RoutedTenant tenant(DatabasePlacement placement, String moveStatus) {
        RegistryTenant registry = new RegistryTenant();
        registry.setTenantKey("4-A");
        registry.setStatus("ACTIVE");
        if (moveStatus != null) {
            RegistryMove move = new RegistryMove();
            move.setStatus(moveStatus);
            move.setError("dibatalkan staff");
            registry.setMove(move);
        }
        return new RoutedTenant(registry, placement);
    }

    @Test
    void shouldCopySwitchAndCleanSourceWhenRegistryMovesToTarget() {
        // Arrange
        when(routing.require("4-A")).thenReturn(tenant(source, RegistryMove.MOVING));
        when(routing.evict("4-A")).thenReturn(Optional.of(tenant(target, RegistryMove.DONE)));

        // Act
        service.move(tenant(source, RegistryMove.MOVING), payload(target));

        // Assert
        verify(creator).ensure(target);
        verify(schema).migrate(any(DataSource.class), any(RoutedTenant.class));
        assertThat(events).containsExactly("remove n2-dedicated/csa_4_a", "copy n1-shared/csa_shared -> n2-dedicated/csa_4_a",
                "remove n1-shared/csa_shared");
        assertThat(store.find("4-A").get().getStage()).isEqualTo(MoveStage.DONE);
        assertThat(service.status("4-A").get().getMoveStatus()).isEqualTo(RegistryMove.DONE);
        assertThat(service.status("4-A").get().getDbKey()).isEqualTo("n2-dedicated");
        assertThat(service.status("4-A").get().getDatabaseName()).isEqualTo("csa_4_a");
    }

    @Test
    void shouldRemoveTargetCopyAndKeepSourceWhenOnivCancels() {
        // Arrange
        when(routing.require("4-A")).thenReturn(tenant(source, RegistryMove.MOVING));
        when(routing.find("4-A")).thenReturn(Optional.of(tenant(source, RegistryMove.FAILED)));
        when(routing.evict("4-A")).thenReturn(Optional.of(tenant(source, RegistryMove.FAILED)));

        // Act
        service.move(tenant(source, RegistryMove.MOVING), payload(target));

        // Assert
        assertThat(events).endsWith("remove n2-dedicated/csa_4_a");
        assertThat(events).doesNotContain("remove n1-shared/csa_shared");
        MoveRecord record = store.find("4-A").get();
        assertThat(record.getStage()).isEqualTo(MoveStage.FAILED);
        assertThat(record.getError()).contains("dibatalkan staff");
        assertThat(service.status("4-A").get().getDbKey()).isEqualTo("n1-shared");
    }

    @Test
    void shouldFailAndRemoveCopyWhenCopyThrows() {
        // Arrange
        when(routing.require("4-A")).thenReturn(tenant(source, RegistryMove.MOVING));
        when(routing.find("4-A")).thenReturn(Optional.of(tenant(source, RegistryMove.MOVING)));
        TenantMoveService failing = new TenantMoveService(routing, catalog, pools, creator, schema, new TenantRows(Engine.MARIADB.getDialect(), new TenantDataMover() {
        }) {
            @Override
            public long copy(DataSource s, DataSource t, RoutedTenant tenant) {
                throw new IllegalStateException("disk penuh");
            }

            @Override
            public long remove(DataSource dataSource, RoutedTenant tenant) {
                events.add("remove " + name(dataSource));
                return 0;
            }
        }, store, Runnable::run, duration -> { }, Clock.systemUTC());

        // Act
        failing.move(tenant(source, RegistryMove.MOVING), payload(target));

        // Assert
        assertThat(store.find("4-A").get().getStage()).isEqualTo(MoveStage.FAILED);
        assertThat(store.find("4-A").get().getError()).isEqualTo("disk penuh");
        assertThat(events).endsWith("remove n2-dedicated/csa_4_a");
    }

    @Test
    void shouldRefuseSecondMoveToOtherTargetWhileRunning() {
        // Arrange
        MoveRecord running = MoveRecord.start("4-A", source, target, 1);
        running.setStage(MoveStage.COPYING);
        store.save(running);
        DatabasePlacement other = new DatabasePlacement("n3", "csa_other", Engine.MARIADB, "h3", 3306, null);

        // Act + Assert
        service.move(tenant(source, RegistryMove.MOVING), payload(target));
        TenantDatabaseException e = catchThrowableOfType(() -> service.move(tenant(source, RegistryMove.MOVING), payload(other)),
                TenantDatabaseException.class);
        assertThat(e.getStatus()).isEqualTo(409);
    }

    @Test
    void shouldFailInterruptedCopyAndResumeSwitchingAfterRestart() {
        // Arrange
        MoveRecord copying = MoveRecord.start("4-A", source, target, 1);
        copying.setStage(MoveStage.COPYING);
        store.save(copying);
        MoveRecord switching = MoveRecord.start("4-B", source, target, 1);
        switching.setTenantKey("4-B");
        switching.setStage(MoveStage.SWITCHING);
        store.save(switching);
        when(routing.find("4-A")).thenReturn(Optional.of(tenant(source, RegistryMove.MOVING)));
        when(routing.evict("4-B")).thenReturn(Optional.of(tenant(target, RegistryMove.DONE)));
        when(routing.require("4-B")).thenReturn(tenant(target, RegistryMove.DONE));

        // Act
        service.recover();

        // Assert
        assertThat(store.find("4-A").get().getStage()).isEqualTo(MoveStage.FAILED);
        assertThat(store.find("4-B").get().getStage()).isEqualTo(MoveStage.DONE);
    }

    // ---------------------------------------------------------------- pindah online

    /** jam yang bisa dimajukan test */
    static final class MovableClock extends Clock {
        final java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000);

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(now.get());
        }

        void advance(java.time.Duration duration) {
            now.addAndGet(duration.toMillis());
        }
    }

    /** penangkap palsu: sisa perubahan diatur test */
    final class FakeCapture implements ChangeCapture {
        long pending;
        List<Map<String, List<List<Object>>>> rounds = new ArrayList<>();
        Set<String> installedNext = new java.util.HashSet<>();

        @Override
        public Set<String> start(DataSource source, DataSource target, RoutedTenant tenant, List<TenantTable> tables) {
            events.add("capture start " + name(source));
            Set<String> installed = installedNext;
            installedNext = new java.util.HashSet<>();
            return installed;
        }

        @Override
        public void copied(DataSource source, DataSource target, RoutedTenant tenant) {
            events.add("capture copied");
        }

        @Override
        public long catchUp(DataSource source, DataSource target, RoutedTenant tenant, Applier applier) {
            if (rounds.isEmpty()) return 0;
            Map<String, List<List<Object>>> changes = rounds.remove(0);
            applier.recopy(changes);
            return changes.size();
        }

        @Override
        public long pending(DataSource source, DataSource target, RoutedTenant tenant) {
            return pending;
        }

        @Override
        public boolean awaitCaughtUp(DataSource source, DataSource target, RoutedTenant tenant, Applier applier, java.time.Duration timeout) {
            events.add("capture drained");
            pending = 0;
            return true;
        }

        @Override
        public void stop(DataSource source, DataSource target, RoutedTenant tenant) {
            events.add("capture stop " + name(source));
        }
    }

    private final MovableClock clock = new MovableClock();
    private final FakeCapture capture = new FakeCapture();
    private final List<java.util.function.Consumer<java.time.Duration>> onSleep = new ArrayList<>();
    private final List<Map<String, List<List<Object>>>> recopied = new ArrayList<>();
    private Runnable duringCutover = () -> { };
    /** baris tenant tabel tanpa primary key "note" di asal; 0 = tidak ada tabel salin utuh */
    private long noteRows = 0;
    private final List<java.util.Set<String>> fullCopyCalls = new ArrayList<>();
    /** baris "note" setelah salin keyset (tabel tumbuh selama SYNCING); 0 = tetap */
    private long noteRowsAfterCopy = 0;

    private final TenantRows onlineRows = new TenantRows(Engine.MARIADB.getDialect(), new TenantDataMover() {
    }) {
        @Override
        public List<TenantTable> copyTables(DataSource source, RoutedTenant tenant) {
            return java.util.Collections.singletonList(TenantTable.rows("orders", "company_id = ?", "4"));
        }

        @Override
        public long copyOnline(DataSource source, DataSource target, RoutedTenant tenant, CopyProgress progress,
                               java.util.function.Predicate<TenantTable> captured) {
            events.add("copy online " + name(source) + " -> " + name(target));
            if (progress.tables().isEmpty()) {
                MoveTableProgress orders = MoveTableProgress.of("orders", 0, MoveTableProgress.Mode.KEYSET);
                orders.setRowsCopied(42);
                orders.setDone(true);
                progress.save(orders);
                if (noteRows > 0) progress.save(MoveTableProgress.of("note", 1, MoveTableProgress.Mode.FULL));
            }
            if (noteRowsAfterCopy > 0) noteRows = noteRowsAfterCopy;
            return 42;
        }

        @Override
        public List<FullCopy> fullCopies(DataSource source, RoutedTenant tenant, java.util.function.Predicate<TenantTable> captured,
                                         java.util.Set<String> only) {
            fullCopyCalls.add(only);
            if (noteRows == 0 || (only != null && !only.contains("note"))) return java.util.Collections.emptyList();
            return java.util.Collections.singletonList(new FullCopy("note", only == null ? FullCopy.NO_PRIMARY_KEY : FullCopy.PLANNED,
                    noteRows));
        }

        @Override
        public long recopy(DataSource source, DataSource target, RoutedTenant tenant, Map<String, List<List<Object>>> changes) {
            recopied.add(changes);
            return changes.size();
        }

        @Override
        public long cutover(DataSource source, DataSource target, RoutedTenant tenant, CopyProgress progress, CutoverGuard guard) {
            events.add("cutover rows");
            duringCutover.run();
            guard.checkpoint();
            return 0;
        }

        @Override
        public long remove(DataSource dataSource, RoutedTenant tenant) {
            events.add("remove " + name(dataSource));
            return 0;
        }
    };

    private final TenantMoveService online = new TenantMoveService(routing, catalog, pools, creator, schema, onlineRows, store,
            Runnable::run, duration -> {
        clock.advance(duration);
        new ArrayList<>(onSleep).forEach(each -> each.accept(duration));
    }, clock, capture, new MoveLimits());

    /** oniv: setelah READY catat MOVING lalu POST cutover */
    private void onivCutsOverWhenReady() {
        when(routing.evict("4-A")).thenReturn(Optional.of(tenant(source, RegistryMove.MOVING)));
        onSleep.add(duration -> {
            if (store.find("4-A").get().getStage() == MoveStage.SYNCING && RegistryMove.MOVING.equals(statusOf()) == false
                    && TenantMoveService.READY.equals(statusOf())) {
                online.cutover(tenant(source, RegistryMove.MOVING));
                when(routing.evict("4-A")).thenReturn(Optional.of(tenant(target, RegistryMove.DONE)));
            }
        });
    }

    private String statusOf() {
        return online.status("4-A").get().getMoveStatus();
    }

    @Test
    void shouldSyncWhileActiveThenCutOverSwitchAndClean() {
        // Arrange
        when(routing.require("4-A")).thenReturn(tenant(source, null));
        when(routing.find("4-A")).thenReturn(Optional.of(tenant(source, null)));
        capture.rounds.add(Map.of("orders", List.of(List.of(1L)), "ignored", List.of(List.of(2L))));
        List<String> seen = new ArrayList<>();
        onSleep.add(duration -> seen.add(statusOf()));
        onivCutsOverWhenReady();

        // Act
        online.move(tenant(source, null), payload(target), true);

        // Assert: penangkap dipasang sebelum salin, dilepas sebelum asal dibersihkan
        assertThat(events).containsSubsequence("remove n2-dedicated/csa_4_a", "capture start n1-shared/csa_shared",
                "copy online n1-shared/csa_shared -> n2-dedicated/csa_4_a", "capture copied", "capture drained", "cutover rows",
                "capture stop n1-shared/csa_shared", "remove n1-shared/csa_shared");
        assertThat(seen).contains(TenantMoveService.READY);
        // hanya tabel keyset yang disalin ulang
        assertThat(recopied).containsExactly(Map.of("orders", List.of(List.of(1L))));
        MoveRecord record = store.find("4-A").get();
        assertThat(record.getStage()).isEqualTo(MoveStage.DONE);
        assertThat(record.getRowsCopied()).isEqualTo(42);
        assertThat(store.tables("4-A")).isEmpty();
        assertThat(statusOf()).isEqualTo(RegistryMove.DONE);
    }

    @Test
    void shouldReportSyncingWithProgressAndRefuseEarlyCutover() {
        // Arrange: salin belum selesai
        MoveRecord record = MoveRecord.startOnline("4-A", source, target, 1);
        record.setRowsCopied(10);
        record.setTablesTotal(3);
        record.setTablesDone(1);
        record.setPendingChanges(7);
        store.save(record);

        // Act
        var status = online.status("4-A").get();
        TenantDatabaseException early = catchThrowableOfType(() -> online.cutover(tenant(source, RegistryMove.MOVING)),
                TenantDatabaseException.class);
        record.setSynced(true);
        when(routing.evict("4-A")).thenReturn(Optional.of(tenant(source, null)));
        TenantDatabaseException notMoving = catchThrowableOfType(() -> online.cutover(tenant(source, null)),
                TenantDatabaseException.class);

        // Assert
        assertThat(status.getMoveStatus()).isEqualTo(TenantMoveService.SYNCING);
        assertThat(status.getDbKey()).isEqualTo("n1-shared");
        assertThat(status.getMoveProgress().getRowsCopied()).isEqualTo(10);
        assertThat(status.getMoveProgress().getTablesDone()).isEqualTo(1);
        assertThat(status.getMoveProgress().getPendingChanges()).isEqualTo(7);
        assertThat(early.getStatus()).isEqualTo(409);
        assertThat(notMoving.getStatus()).isEqualTo(409);
        assertThat(online.status("4-A").get().getMoveStatus()).isEqualTo(TenantMoveService.READY);
        assertThat(online.isSyncing("4-A")).isTrue();
    }

    @Test
    void shouldFailWhenChangesDoNotCatchUpWithinLimit() {
        // Arrange: penulis yang tidak pernah reda
        when(routing.require("4-A")).thenReturn(tenant(source, null));
        when(routing.find("4-A")).thenReturn(Optional.of(tenant(source, null)));
        capture.pending = 50_000;

        // Act
        online.move(tenant(source, null), payload(target), true);

        // Assert: penangkap dilepas, salinan tujuan dibuang, tenant tetap di asal
        MoveRecord record = store.find("4-A").get();
        assertThat(record.getStage()).isEqualTo(MoveStage.FAILED);
        assertThat(record.getError()).contains("perubahan tidak terkejar");
        assertThat(events).endsWith("capture stop n1-shared/csa_shared", "remove n2-dedicated/csa_4_a");
        assertThat(online.status("4-A").get().getDbKey()).isEqualTo("n1-shared");
        assertThat(online.isSyncing("4-A")).isFalse();
    }

    @Test
    void shouldRefuseOnlineMoveBeforeAnyTriggerWhenFullCopyAtCutoverIsTooBig() {
        // Arrange: tabel tanpa primary key 150.000 baris tenant (batas 100.000)
        when(routing.require("4-A")).thenReturn(tenant(source, null));
        when(routing.find("4-A")).thenReturn(Optional.of(tenant(source, null)));
        noteRows = 150_000;

        // Act
        OnlineMoveNotSuitableException e = catchThrowableOfType(() -> online.move(tenant(source, null), payload(target), true),
                OnlineMoveNotSuitableException.class);

        // Assert: 409, tidak ada catatan, trigger, maupun salinan tujuan
        assertThat(e.getStatus()).isEqualTo(409);
        assertThat(e.getMessage()).startsWith("ONLINE_MOVE_NOT_SUITABLE").contains("tabel note 150000 baris > 100000");
        assertThat(e.getEstimate().getOffending()).extracting(TenantRows.FullCopy::getTable).containsExactly("note");
        assertThat(e.getEstimate().getSeconds()).isEqualTo(15);
        assertThat(store.find("4-A")).isEmpty();
        assertThat(events).isEmpty();
    }

    @Test
    void shouldRefuseWhenEstimatedCutoverIsOverTargetEvenIfEachTableIsSmall() {
        MoveLimits limits = new MoveLimits();
        limits.setFullCopyRowsPerSecond(100);
        TenantMoveService slow = new TenantMoveService(routing, catalog, pools, creator, schema, onlineRows, store, Runnable::run,
                duration -> { }, clock, capture, limits);
        noteRows = 90_000;

        OnlineMoveNotSuitableException e = catchThrowableOfType(() -> slow.move(tenant(source, null), payload(target), true),
                OnlineMoveNotSuitableException.class);

        assertThat(e.getMessage()).contains("perkiraan cutover 900 detik (90000 baris) > target 300 detik");
        assertThat(e.getEstimate().getOffending()).extracting(TenantRows.FullCopy::getTable).containsExactly("note");
        assertThat(events).isEmpty();
    }

    @Test
    void shouldFailAtReadyWhenFullCopyTableGrewOverLimit() {
        // Arrange: 50.000 baris saat POST move, tumbuh menjadi 120.000 sebelum READY
        when(routing.require("4-A")).thenReturn(tenant(source, null));
        when(routing.find("4-A")).thenReturn(Optional.of(tenant(source, null)));
        noteRows = 50_000;
        noteRowsAfterCopy = 120_000;

        // Act
        online.move(tenant(source, null), payload(target), true);

        // Assert: FAILED sebelum cutover diminta, dibersihkan seperti gagal lain
        MoveRecord record = store.find("4-A").get();
        assertThat(record.getStage()).isEqualTo(MoveStage.FAILED);
        assertThat(record.getError()).startsWith("ONLINE_MOVE_NOT_SUITABLE").contains("tabel note 120000 baris");
        assertThat(record.getFullCopyRows()).isEqualTo(120_000);
        assertThat(fullCopyCalls).contains(null, java.util.Collections.singleton("note"));
        assertThat(events).endsWith("capture stop n1-shared/csa_shared", "remove n2-dedicated/csa_4_a");
        assertThat(events).doesNotContain("cutover rows");
    }

    @Test
    void shouldAbortCutoverThatExceedsMaintenanceLimit() {
        // Arrange
        when(routing.require("4-A")).thenReturn(tenant(source, null));
        when(routing.find("4-A")).thenReturn(Optional.of(tenant(source, RegistryMove.MOVING)));
        onivCutsOverWhenReady();
        duringCutover = () -> clock.advance(java.time.Duration.ofMinutes(11));

        // Act
        online.move(tenant(source, null), payload(target), true);

        // Assert
        MoveRecord record = store.find("4-A").get();
        assertThat(record.getStage()).isEqualTo(MoveStage.FAILED);
        assertThat(record.getError()).contains("batas maintenance 600 detik");
        assertThat(events).contains("capture stop n1-shared/csa_shared");
        assertThat(events).doesNotContain("remove n1-shared/csa_shared");
        assertThat(online.status("4-A").get().getMoveStatus()).isEqualTo(RegistryMove.FAILED);
    }

    @Test
    void shouldResumeSyncingAfterRestartAndRecopyTableWhoseTriggerWasLost() {
        // Arrange: SYNCING dengan progres; trigger tabel orders hilang selama aplikasi mati
        MoveRecord record = MoveRecord.startOnline("4-A", source, target, 1);
        record.setSynced(true);
        store.save(record);
        MoveTableProgress orders = MoveTableProgress.of("orders", 0, MoveTableProgress.Mode.KEYSET);
        orders.setRowsCopied(42);
        orders.setLastPk("[\"42\"]");
        orders.setDone(true);
        store.saveTable("4-A", orders);
        capture.installedNext.add("orders");
        MoveRecord failed = MoveRecord.startOnline("4-B", source, target, 1);
        failed.setTenantKey("4-B");
        failed.setStage(MoveStage.FAILED);
        failed.setUpdatedAt(clock.millis());
        store.save(failed);
        when(routing.require("4-A")).thenReturn(tenant(source, null));
        when(routing.find("4-A")).thenReturn(Optional.of(tenant(source, null)));
        when(routing.find("4-B")).thenReturn(Optional.of(tenant(source, null)));
        onivCutsOverWhenReady();

        // Act
        online.recover();

        // Assert: tidak dibatalkan; asal tidak dibersihkan dari awal; tabel disalin ulang; sisa trigger 4-B dilepas
        assertThat(events.get(0)).isEqualTo("capture stop n1-shared/csa_shared");
        assertThat(events).doesNotContain("remove n2-dedicated/csa_4_a");
        assertThat(events).containsSubsequence("capture start n1-shared/csa_shared", "copy online n1-shared/csa_shared -> n2-dedicated/csa_4_a");
        assertThat(store.find("4-A").get().getStage()).isEqualTo(MoveStage.DONE);
    }

    @Test
    void shouldResumeSyncingOnOneInstanceOnlyAndTakeOverWhenOwnerHeartbeatIsStale() {
        // Arrange: SYNCING; dua instance berbagi store, executor masing-masing ditahan
        MoveRecord record = MoveRecord.startOnline("4-A", source, target, 1);
        record.setSynced(true);
        store.save(record);
        store.saveTable("4-A", MoveTableProgress.of("orders", 0, MoveTableProgress.Mode.KEYSET));
        when(routing.require("4-A")).thenReturn(tenant(source, null));
        when(routing.find("4-A")).thenReturn(Optional.of(tenant(source, null)));
        onivCutsOverWhenReady();
        List<Runnable> first = new ArrayList<>();
        List<Runnable> second = new ArrayList<>();
        TenantMoveService a = instance(first::add);
        TenantMoveService b = instance(second::add);

        // Act: instance lain hidup memegang klaim, lalu keduanya start
        store.claim("4-A", "instance-hidup", clock.millis(), 0);
        a.recover();
        b.recover();
        first.forEach(Runnable::run);
        second.forEach(Runnable::run);

        // Assert: tidak ada yang melanjutkan selama pemilik hidup
        assertThat(events).doesNotContain("capture start n1-shared/csa_shared");
        assertThat(store.find("4-A").get().getStage()).isEqualTo(MoveStage.SYNCING);

        // Act: pemilik mati (heartbeat basi), kedua instance menjalankan cek berkala
        clock.advance(java.time.Duration.ofMinutes(3));
        first.clear();
        second.clear();
        a.tick();
        b.tick();
        first.forEach(Runnable::run);
        second.forEach(Runnable::run);

        // Assert: hanya satu instance yang mengambil alih dan menyelesaikan
        assertThat(first.size() + second.size()).isEqualTo(1);
        assertThat(events.stream().filter("capture start n1-shared/csa_shared"::equals).count()).isEqualTo(1);
        assertThat(store.find("4-A").get().getStage()).isEqualTo(MoveStage.DONE);
        assertThat(store.owners.get("4-A")[0]).isNull();
        a.shutdown();
        b.shutdown();
    }

    @Test
    void shouldStopWithoutChangingStageWhenClaimIsTakenOver() {
        // Arrange: instance ini menyalin; di tengah salin instance lain mengambil klaim (heartbeat dianggap basi)
        MoveRecord record = MoveRecord.startOnline("4-A", source, target, 1);
        store.save(record);
        when(routing.require("4-A")).thenReturn(tenant(source, null));
        when(routing.find("4-A")).thenReturn(Optional.of(tenant(source, null)));
        onSleep.add(duration -> {
            if (store.find("4-A").get().getStage() == MoveStage.SYNCING) {
                store.claim("4-A", "instance-lain", clock.millis(), Long.MAX_VALUE);
                online.tick();
            }
        });

        // Act
        online.recover();

        // Assert: tahap tetap SYNCING, penangkap tidak dilepas, klaim tetap milik instance lain
        assertThat(store.find("4-A").get().getStage()).isEqualTo(MoveStage.SYNCING);
        assertThat(events).doesNotContain("capture stop n1-shared/csa_shared");
        assertThat(store.owners.get("4-A")[0]).isEqualTo("instance-lain");
        online.shutdown();
    }

    private TenantMoveService instance(java.util.concurrent.Executor executor) {
        return new TenantMoveService(routing, catalog, pools, creator, schema, onlineRows, store, executor, duration -> {
            clock.advance(duration);
            new ArrayList<>(onSleep).forEach(each -> each.accept(duration));
        }, clock, capture, new MoveLimits());
    }

    @Test
    void shouldRefuseOnlineMoveWithoutChangeCapture() {
        TenantDatabaseException e = catchThrowableOfType(() -> service.move(tenant(source, null), payload(target), true),
                TenantDatabaseException.class);
        assertThat(e.getStatus()).isEqualTo(404);
        assertThat(store.find("4-A")).isEmpty();
    }

    static class InMemoryStore implements MoveStore {
        final Map<String, MoveRecord> records = new LinkedHashMap<>();
        final Map<String, Map<String, MoveTableProgress>> tables = new LinkedHashMap<>();
        /** tenant -> {pemilik, heartbeat} */
        final Map<String, Object[]> owners = new LinkedHashMap<>();

        @Override
        public boolean claims() {
            return true;
        }

        @Override
        public synchronized boolean claim(String tenantKey, String owner, long now, long staleBefore) {
            if (!records.containsKey(tenantKey)) return false;
            Object[] current = owners.get(tenantKey);
            if (current != null && current[0] != null && !current[0].equals(owner) && (long) current[1] >= staleBefore) return false;
            owners.put(tenantKey, new Object[]{owner, now});
            return true;
        }

        @Override
        public synchronized boolean heartbeat(String tenantKey, String owner, long now) {
            Object[] current = owners.get(tenantKey);
            if (current == null || !owner.equals(current[0])) return false;
            current[1] = now;
            return true;
        }

        @Override
        public synchronized void unclaim(String tenantKey, String owner) {
            Object[] current = owners.get(tenantKey);
            if (current != null && owner.equals(current[0])) current[0] = null;
        }

        @Override
        public List<MoveTableProgress> tables(String tenantKey) {
            List<MoveTableProgress> list = new ArrayList<>(tables.getOrDefault(tenantKey, Map.of()).values());
            list.sort(java.util.Comparator.comparingInt(MoveTableProgress::getOrdinal));
            return list;
        }

        @Override
        public void saveTable(String tenantKey, MoveTableProgress progress) {
            tables.computeIfAbsent(tenantKey, k -> new LinkedHashMap<>()).put(progress.getTableName(), progress);
        }

        @Override
        public void clearTables(String tenantKey) {
            tables.remove(tenantKey);
        }

        @Override
        public List<MoveRecord> failedOnline(long since) {
            return records.values().stream().filter(r -> r.isOnline() && r.getStage() == MoveStage.FAILED && r.getUpdatedAt() >= since)
                    .collect(Collectors.toList());
        }

        @Override
        public Optional<MoveRecord> find(String tenantKey) {
            return Optional.ofNullable(records.get(tenantKey));
        }

        @Override
        public List<MoveRecord> running() {
            return records.values().stream().filter(r -> r.getStage().isRunning()).collect(Collectors.toList());
        }

        @Override
        public void save(MoveRecord record) {
            records.put(record.getTenantKey(), record);
        }
    }
}
