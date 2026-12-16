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

    static class InMemoryStore implements MoveStore {
        final Map<String, MoveRecord> records = new LinkedHashMap<>();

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
