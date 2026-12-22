package com.onevour.core.oniv.tenant.move;

import com.onevour.core.oniv.tenant.DatabasePlacement;
import com.onevour.core.oniv.tenant.Engine;
import com.onevour.core.oniv.tenant.MoveTlsException;
import com.onevour.core.oniv.tenant.Node;
import com.onevour.core.oniv.tenant.NodeCatalog;
import com.onevour.core.oniv.tenant.NodeCredentials;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantPools;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.provisioning.TenantDatabaseCreator;
import com.onevour.core.oniv.tenant.provisioning.TenantSchema;
import com.onevour.core.registry.model.RegistryMove;
import com.onevour.core.registry.model.RegistryTenant;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLHandshakeException;
import javax.sql.DataSource;
import java.sql.SQLException;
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
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Pindah DB tls_required (2.6.1): semua koneksi lewat pool TLS terverifikasi, gagal TLS = gagal dengan kode, tidak
 * pernah turun ke pool biasa. Pool palsu mencatat jenis koneksi yang dibuka ("tls n1/db" / "plain n1/db").
 */
class TenantMoveTlsTest {

    private final TenantRouting routing = mock(TenantRouting.class);
    private final NodeCatalog catalog = new NodeCatalog(Engine.MARIADB, NodeCredentials.local("dev", "dev"));
    private final TenantDatabaseCreator creator = mock(TenantDatabaseCreator.class);
    private final TenantSchema schema = mock(TenantSchema.class);
    private final TenantMoveServiceTest.InMemoryStore store = new TenantMoveServiceTest.InMemoryStore();
    private final List<String> events = new ArrayList<>();
    private final Map<String, DataSource> opened = new HashMap<>();
    /** kesalahan saat pool TLS dibuka koneksinya; null = berhasil */
    private SQLException tlsFailure;

    private final TenantPools pools = new TenantPools(catalog) {
        @Override
        protected DataSource open(Node node, String database) {
            return fake("plain " + node.getKey() + "/" + database, null);
        }

        @Override
        protected DataSource openVerified(Node node, String database) {
            return fake("tls " + node.getKey() + "/" + database, tlsFailure);
        }

        @Override
        protected void release(String nodeKey, DataSource dataSource) {
        }
    };

    private DataSource fake(String name, SQLException failure) {
        DataSource dataSource = mock(DataSource.class);
        if (failure != null) {
            try {
                when(dataSource.getConnection()).thenThrow(failure);
            } catch (SQLException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
        opened.put(name, dataSource);
        return dataSource;
    }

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

    private final DatabasePlacement source = new DatabasePlacement("n1-shared", "csa_shared", Engine.MARIADB, "h1.jkt", 3306, null);
    private final DatabasePlacement target = new DatabasePlacement("n2-sgp", "csa_4_a", Engine.MARIADB, "h2.sgp", 3306, null);

    private String name(DataSource dataSource) {
        return opened.entrySet().stream().filter(e -> e.getValue() == dataSource).map(Map.Entry::getKey).collect(Collectors.joining());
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
            registry.setMove(move);
        }
        return new RoutedTenant(registry, placement);
    }

    private void registryMovesToTarget() {
        when(routing.require("4-A")).thenReturn(tenant(source, RegistryMove.MOVING));
        when(routing.find("4-A")).thenReturn(Optional.of(tenant(source, RegistryMove.MOVING)));
        when(routing.evict("4-A")).thenReturn(Optional.of(tenant(target, RegistryMove.DONE)));
    }

    @Test
    void shouldMoveOnlyThroughVerifiedTlsConnectionsWhenTlsRequired() {
        // Arrange
        registryMovesToTarget();

        // Act
        service.move(tenant(source, RegistryMove.MOVING), payload(target), false, true);

        // Assert
        assertThat(events).containsExactly("remove tls n2-sgp/csa_4_a", "copy tls n1-shared/csa_shared -> tls n2-sgp/csa_4_a",
                "remove tls n1-shared/csa_shared");
        assertThat(opened.keySet()).noneMatch(name -> name.startsWith("plain"));
        verify(creator).exists(target, true);
        verify(creator).ensure(target, true);
        assertThat(store.find("4-A").get().isTlsRequired()).isTrue();
        assertThat(store.find("4-A").get().getStage()).isEqualTo(MoveStage.DONE);
    }

    @Test
    void shouldMoveExactlyAs260WhenTlsIsNotRequired() {
        // Arrange
        registryMovesToTarget();

        // Act
        service.move(tenant(source, RegistryMove.MOVING), payload(target), false, false);

        // Assert
        assertThat(events).containsExactly("remove plain n2-sgp/csa_4_a", "copy plain n1-shared/csa_shared -> plain n2-sgp/csa_4_a",
                "remove plain n1-shared/csa_shared");
        assertThat(opened.keySet()).noneMatch(name -> name.startsWith("tls"));
        verify(creator).ensure(target);
        verify(creator, never()).ensure(any(DatabasePlacement.class), anyBoolean());
        verify(creator, never()).exists(any(DatabasePlacement.class), anyBoolean());
        assertThat(store.find("4-A").get().isTlsRequired()).isFalse();
    }

    @Test
    void shouldRefuseWithTlsRequiredAndNoPlaintextWhenSourceServerHasNoTls() {
        // Arrange
        tlsFailure = new SQLException("Trying to connect with ssl, but ssl not enabled in the server");

        // Act
        MoveTlsException e = catchThrowableOfType(
                () -> service.move(tenant(source, RegistryMove.MOVING), payload(target), false, true), MoveTlsException.class);

        // Assert
        assertThat(e.getError()).isEqualTo(MoveTlsException.REQUIRED);
        assertThat(e.getStatus()).isEqualTo(422);
        assertThat(e.getMessage()).startsWith("MOVE_TLS_REQUIRED: server DB asal n1-shared/csa_shared tidak menerima TLS");
        assertThat(opened.keySet()).noneMatch(name -> name.startsWith("plain"));
        assertThat(store.find("4-A")).isEmpty();
        assertThat(pools.keys()).isEmpty();
    }

    @Test
    void shouldRefuseWithoutRecordWhenTargetTlsVerificationFails() {
        // Arrange
        MoveTlsException refused = new MoveTlsException(MoveTlsException.FAILED, "verifikasi TLS server DB n2-sgp/csa_4_a gagal", null);
        when(creator.exists(target, true)).thenThrow(refused);

        // Act
        MoveTlsException e = catchThrowableOfType(
                () -> service.move(tenant(source, RegistryMove.MOVING), payload(target), false, true), MoveTlsException.class);

        // Assert
        assertThat(e.getError()).isEqualTo(MoveTlsException.FAILED);
        assertThat(store.find("4-A")).isEmpty();
        verify(creator, never()).ensure(any(DatabasePlacement.class));
        verify(creator, never()).exists(target);
    }

    @Test
    void shouldFailMoveWithTlsCodeAndNoPlaintextRetryWhenTlsBreaksDuringCopy() {
        // Arrange
        registryMovesToTarget();
        TenantMoveService breaking = new TenantMoveService(routing, catalog, pools, creator, schema,
                new TenantRows(Engine.MARIADB.getDialect(), new TenantDataMover() {
                }) {
                    @Override
                    public long copy(DataSource s, DataSource t, RoutedTenant tenant) {
                        throw new IllegalStateException("Could not get JDBC Connection", new SQLException("SSL error",
                                new SSLHandshakeException("PKIX path building failed")));
                    }

                    @Override
                    public long remove(DataSource dataSource, RoutedTenant tenant) {
                        events.add("remove " + name(dataSource));
                        return 0;
                    }
                }, store, Runnable::run, duration -> { }, Clock.systemUTC());

        // Act
        breaking.move(tenant(source, RegistryMove.MOVING), payload(target), false, true);

        // Assert
        MoveRecord record = store.find("4-A").get();
        assertThat(record.getStage()).isEqualTo(MoveStage.FAILED);
        assertThat(record.getError()).startsWith("MOVE_TLS_FAILED: verifikasi TLS server DB n1-shared/csa_shared / n2-sgp/csa_4_a gagal");
        assertThat(opened.keySet()).noneMatch(name -> name.startsWith("plain"));
        assertThat(breaking.status("4-A").get().getMoveError()).startsWith("MOVE_TLS_FAILED");
    }

    @Test
    void shouldRefuseTlsRequestThatWouldJoinRunningPlaintextMoveToSameTarget() {
        // Arrange
        MoveRecord running = MoveRecord.start("4-A", source, target, 1);
        running.setStage(MoveStage.COPYING);
        store.save(running);

        // Act
        com.onevour.core.oniv.tenant.TenantDatabaseException e = catchThrowableOfType(
                () -> service.move(tenant(source, RegistryMove.MOVING), payload(target), false, true),
                com.onevour.core.oniv.tenant.TenantDatabaseException.class);

        // Assert
        assertThat(e.getStatus()).isEqualTo(409);
        assertThat(e.getMessage()).contains("tanpa TLS");
    }
}
