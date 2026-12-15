package com.onevour.core.registry;

import com.onevour.core.registry.model.RegistryDatabase;
import com.onevour.core.registry.model.RegistryPage;
import com.onevour.core.registry.model.RegistryTenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TenantCacheTest {

    private static final Duration OVERLAP = Duration.ofMinutes(2);

    @TempDir
    Path dir;

    private RegistryClient client;

    private TenantSnapshot snapshot;

    private TenantCache cache;

    private final List<String> changes = new ArrayList<>();

    @BeforeEach
    void setUp() {
        client = mock(RegistryClient.class);
        when(client.getApplication()).thenReturn("SALESMAN");
        snapshot = new TenantSnapshot(dir.resolve("snapshot.json"), "SALESMAN");
        Clock clock = Clock.fixed(Instant.ofEpochMilli(10_000_000L), ZoneOffset.UTC);
        cache = new TenantCache(client, snapshot, OVERLAP, 2, clock);
        cache.addListener((before, after) -> changes.add((before == null ? "new " : "changed ") + after.getTenantKey()));
    }

    private static RegistryTenant tenant(String key, long modified, String dbKey) {
        RegistryDatabase database = new RegistryDatabase();
        database.setDbKey(dbKey);
        RegistryTenant tenant = new RegistryTenant();
        tenant.setTenantKey(key);
        tenant.setModifiedDate(modified);
        tenant.setLoginCode(key.toLowerCase());
        tenant.setDatabase(database);
        return tenant;
    }

    private static RegistryPage<RegistryTenant> page(boolean last, RegistryTenant... tenants) {
        RegistryPage<RegistryTenant> page = new RegistryPage<>();
        page.setValues(new ArrayList<>(List.of(tenants)));
        page.setLast(last);
        return page;
    }

    @Test
    void shouldLoadEveryPageAndWriteSnapshotWhenRegistryUp() {
        // Arrange
        when(client.tenantPage(eq(0), eq(2), isNull())).thenReturn(page(false, tenant("A", 100, "db1"), tenant("B", 300, "db1")));
        when(client.tenantPage(eq(1), eq(2), isNull())).thenReturn(page(true, tenant("C", 200, "db2")));

        // Act
        cache.start();

        // Assert
        assertThat(cache.all()).extracting(RegistryTenant::getTenantKey).containsExactlyInAnyOrder("A", "B", "C");
        assertThat(cache.getWatermark()).isEqualTo(300L);
        assertThat(cache.isFromSnapshot()).isFalse();
        assertThat(snapshot.read()).isPresent();
        assertThat(snapshot.read().get().getTenants()).hasSize(3);
        assertThat(changes).isEmpty();
    }

    @Test
    void shouldStartFromSnapshotWhenRegistryDown() {
        // Arrange
        snapshot.write(List.of(tenant("A", 100, "db1")), 100L);
        when(client.tenantPage(anyInt(), anyInt(), any())).thenThrow(new RegistryException("down", null));

        // Act
        cache.start();

        // Assert
        assertThat(cache.isFromSnapshot()).isTrue();
        assertThat(cache.find("A")).isPresent();
        assertThat(cache.getWatermark()).isEqualTo(100L);
    }

    @Test
    void shouldFailStartWhenRegistryDownAndNoSnapshot() {
        // Arrange
        when(client.tenantPage(anyInt(), anyInt(), any())).thenThrow(new RegistryException("down", null));

        // Act
        Throwable thrown = catchThrowable(() -> cache.start());

        // Assert
        assertThat(thrown).isInstanceOf(IllegalStateException.class).hasMessageContaining("snapshot");
    }

    @Test
    void shouldReloadAllAndNotifyWhenRegistryBackAfterSnapshotStart() {
        // Arrange
        snapshot.write(List.of(tenant("A", 100, "db1")), 100L);
        when(client.tenantPage(anyInt(), anyInt(), any()))
                .thenThrow(new RegistryException("down", null))
                .thenReturn(page(true, tenant("A", 150, "db2"), tenant("B", 120, "db1")));
        cache.start();

        // Act
        cache.refresh();

        // Assert
        assertThat(cache.isFromSnapshot()).isFalse();
        assertThat(cache.find("A").get().getDatabase().getDbKey()).isEqualTo("db2");
        assertThat(changes).containsExactlyInAnyOrder("changed A", "new B");
    }

    @Test
    void shouldAskDeltaFromWatermarkMinusOverlapWhenRefreshing() {
        // Arrange
        long watermark = 1_000_000L;
        when(client.tenantPage(eq(0), eq(2), isNull())).thenReturn(page(true, tenant("A", watermark, "db1")));
        cache.start();
        long expectedFrom = watermark - OVERLAP.toMillis();
        when(client.tenantPage(0, 2, expectedFrom)).thenReturn(page(true, tenant("A", watermark + 5, "db2")));

        // Act
        cache.refresh();

        // Assert
        verify(client).tenantPage(0, 2, expectedFrom);
        assertThat(cache.find("A").get().getDatabase().getDbKey()).isEqualTo("db2");
        assertThat(cache.getWatermark()).isEqualTo(watermark + 5);
        assertThat(changes).containsExactly("changed A");
    }

    @Test
    void shouldIgnoreOlderVersionWhenDeltaOverlaps() {
        // Arrange
        when(client.tenantPage(eq(0), eq(2), isNull())).thenReturn(page(true, tenant("A", 500_000, "db2")));
        cache.start();
        when(client.tenantPage(eq(0), eq(2), any(Long.class))).thenReturn(page(true, tenant("A", 400_000, "db1")));

        // Act
        cache.refresh();

        // Assert
        assertThat(cache.find("A").get().getDatabase().getDbKey()).isEqualTo("db2");
        assertThat(changes).isEmpty();
    }

    @Test
    void shouldKeepCacheWhenDeltaFails() {
        // Arrange
        when(client.tenantPage(eq(0), eq(2), isNull())).thenReturn(page(true, tenant("A", 100, "db1")));
        cache.start();
        when(client.tenantPage(eq(0), eq(2), any(Long.class))).thenThrow(new RegistryException("down", null));

        // Act
        cache.refresh();

        // Assert
        assertThat(cache.find("A")).isPresent();
    }

    @Test
    void shouldFetchOnceAndRememberMissWhenTenantUnknown() {
        // Arrange
        when(client.tenantPage(eq(0), eq(2), isNull())).thenReturn(page(true));
        when(client.tenant("X")).thenReturn(Optional.empty());
        cache.start();

        // Act
        Optional<RegistryTenant> first = cache.find("X");
        Optional<RegistryTenant> second = cache.find("X");

        // Assert
        assertThat(first).isEmpty();
        assertThat(second).isEmpty();
        verify(client, times(1)).tenant("X");
    }

    @Test
    void shouldCacheTenantWhenFetchedOnMiss() {
        // Arrange
        when(client.tenantPage(eq(0), eq(2), isNull())).thenReturn(page(true));
        when(client.tenant("NEW")).thenReturn(Optional.of(tenant("NEW", 700, "db1")));
        cache.start();

        // Act
        cache.find("NEW");
        Optional<RegistryTenant> again = cache.find("NEW");

        // Assert
        assertThat(again).isPresent();
        verify(client, times(1)).tenant("NEW");
        assertThat(changes).containsExactly("new NEW");
    }

    @Test
    void shouldFindByLoginCodeIgnoringCase() {
        // Arrange
        when(client.tenantPage(eq(0), eq(2), isNull())).thenReturn(page(true, tenant("PT-MAJU", 100, "db1")));
        cache.start();

        // Act
        Optional<RegistryTenant> found = cache.findByLoginCode(" PT-Maju ");

        // Assert
        assertThat(found).isPresent();
        verify(client, never()).tenantByLoginCode(any());
    }

    @Test
    void shouldReplaceAndNotifyWhenWriteResultPut() {
        // Arrange
        when(client.tenantPage(eq(0), eq(2), isNull())).thenReturn(page(true, tenant("A", 100, "db1")));
        cache.start();

        // Act
        cache.put(tenant("A", 200, "db3"));

        // Assert
        assertThat(cache.find("A").get().getDatabase().getDbKey()).isEqualTo("db3");
        assertThat(snapshot.read().get().getWatermark()).isEqualTo(200L);
        assertThat(changes).containsExactly("changed A");
    }
}
