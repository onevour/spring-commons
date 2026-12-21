package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.DatabasePlacement;
import com.onevour.core.oniv.tenant.Engine;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantPools;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.Tier;
import com.onevour.core.oniv.tenant.move.TenantRows;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionPurgeRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionPurgeResult;
import com.onevour.core.registry.model.RegistryTenant;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** hapus permanen tenant yang dicabut: kunci tenant key aplikasi, pengaman ULID dan status pencabutan */
class TenantPurgeServiceTest {

    private static final String ONIV = "01M9SWEEK98DV3SVT9CEW8FTHT";

    private final TenantRouting routing = mock(TenantRouting.class);
    private final TenantPools pools = mock(TenantPools.class);
    private final TenantDatabaseCreator creator = mock(TenantDatabaseCreator.class);
    private final TenantRows rows = mock(TenantRows.class);
    private final TenantSeeder seeder = mock(TenantSeeder.class);
    private final DataSource dataSource = mock(DataSource.class);
    // 2026-12-21 10:00 UTC
    private final TenantPurgeService service = new TenantPurgeService(routing, pools, creator, rows, seeder,
            Clock.fixed(Instant.parse("2026-12-21T10:00:00Z"), ZoneOffset.UTC));

    @Test
    void shouldDeleteRowsOnlyWhenRemovedTenantIsInSharedDatabase() {
        // Arrange
        RoutedTenant tenant = tenant("S001", "SUSPENDED", "2026-12-21", Tier.SHARED);
        registered(tenant);
        Map<String, Long> deleted = new LinkedHashMap<>();
        deleted.put("journal", 0L);
        deleted.put("account", 68L);
        when(rows.purge(eq(dataSource), eq(tenant), any(), any())).thenReturn(deleted);
        java.util.List<String> order = new java.util.ArrayList<>();
        when(seeder.beforePurge(dataSource, tenant)).thenReturn(() -> order.add("files"));
        org.mockito.Mockito.doAnswer(i -> order.add("purged")).when(seeder).purged(tenant);

        // Act
        ProvisionPurgeResult result = service.purge("S001", request(ONIV));

        // Assert
        assertThat(result.getStatus()).isEqualTo(ProvisionPurgeResult.PURGED);
        assertThat(result.getMode()).isEqualTo(ProvisionPurgeResult.DELETE_ROWS);
        assertThat(result.getRows()).isEqualTo(68);
        verify(creator, never()).drop(any());
        assertThat(order).containsExactly("files", "purged");
    }

    @Test
    void shouldQueueTenantFilesBeforeRowsAndReleaseThemAfterRowsAreDeleted() {
        // Arrange: antrean file (aplikasi punya TenantFileStore)
        FilePurgeQueue queue = mock(FilePurgeQueue.class);
        TenantPurgeService withFiles = new TenantPurgeService(routing, pools, creator, rows, seeder,
                Clock.fixed(Instant.parse("2026-12-21T10:00:00Z"), ZoneOffset.UTC), queue);
        RoutedTenant tenant = tenant("S001", "SUSPENDED", "2026-12-21", Tier.SHARED);
        registered(tenant);
        java.util.List<TenantFile> files = Arrays.asList(new TenantFile("s3", "photo/S001/a.jpg"), new TenantFile("s3", "doc/S001/b.pdf"));
        when(seeder.purgeFiles(dataSource, tenant)).thenReturn(files);
        when(rows.purge(eq(dataSource), eq(tenant), any(), any())).thenReturn(Collections.singletonMap("employee", 2L));
        when(queue.pending("S001")).thenReturn(2L);

        // Act
        ProvisionPurgeResult result = withFiles.purge("S001", request(ONIV));

        // Assert: WAITING dulu, baris dihapus, baru dilepas ke worker (purge tidak menunggu file terhapus)
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(queue, rows);
        order.verify(queue).hold(org.mockito.ArgumentMatchers.eq("S001"), org.mockito.ArgumentMatchers.eq(files),
                org.mockito.ArgumentMatchers.anyLong());
        order.verify(rows).purge(eq(dataSource), eq(tenant), any(), any());
        order.verify(queue).release(eq("S001"), org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.anyLong());
        assertThat(result.getFilesQueued()).isEqualTo(2);
        assertThat(result.getFilesPending()).isEqualTo(2);
    }

    @Test
    void shouldRefusePurgeBeforeDeletingRowsWhenTenantHasFilesButAppHasNoFileStore() {
        // Arrange: service tanpa antrean file
        RoutedTenant tenant = tenant("S001", "SUSPENDED", "2026-12-21", Tier.SHARED);
        registered(tenant);
        when(seeder.purgeFiles(dataSource, tenant)).thenReturn(Collections.singletonList(new TenantFile("s3", "photo/a.jpg")));

        // Act
        Throwable refused = catchThrowable(() -> service.purge("S001", request(ONIV)));

        // Assert
        assertThat(((TenantDatabaseException) refused).getStatus()).isEqualTo(501);
        verify(rows, never()).purge(any(), any(), any(), any());
    }

    @Test
    void shouldReleaseWaitingFilesAndReportPendingWhenPurgeIsRepeated() {
        // Arrange: purge sebelumnya terputus setelah baris terhapus; tenant sudah tidak terdaftar
        FilePurgeQueue queue = mock(FilePurgeQueue.class);
        TenantPurgeService withFiles = new TenantPurgeService(routing, pools, creator, rows, seeder,
                Clock.fixed(Instant.parse("2026-12-21T10:00:00Z"), ZoneOffset.UTC), queue);
        when(routing.evict("S001")).thenReturn(Optional.empty());
        when(queue.pending("S001")).thenReturn(5L);

        // Act
        ProvisionPurgeResult result = withFiles.purge("S001", request(ONIV));

        // Assert
        assertThat(result.getStatus()).isEqualTo(ProvisionPurgeResult.ALREADY_PURGED);
        assertThat(result.getFilesPending()).isEqualTo(5);
        verify(queue).release(eq("S001"), org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void shouldDropOwnDatabaseWithoutDeletingRowsWhenTierIsDedicated() {
        // Arrange
        RoutedTenant tenant = tenant("E009", "SUSPENDED", "2026-12-20", Tier.DEDICATED);
        registered(tenant);
        RoutedTenant site = tenant("E009-S002", "SUSPENDED", null, Tier.DEDICATED);
        when(routing.sameDatabase(tenant)).thenReturn(Arrays.asList(tenant, site));
        when(creator.exists(tenant.getPlacement())).thenReturn(true);
        when(rows.purge(eq(dataSource), eq(tenant), any(), any())).thenReturn(Collections.singletonMap("account", 3L));

        // Act
        ProvisionPurgeResult result = service.purge("E009", request(ONIV));

        // Assert
        assertThat(result.getMode()).isEqualTo(ProvisionPurgeResult.DROP_DATABASE);
        verify(pools).close(tenant.getPlacement().poolKey());
        verify(creator).drop(tenant.getPlacement());
        verify(rows, never()).purge(any(), any(), any(), any());
    }

    @Test
    void shouldKeepDedicatedDatabaseWhenAnotherCompanyUsesIt() {
        // Arrange
        RoutedTenant tenant = tenant("E009", "SUSPENDED", "2026-12-20", Tier.DEDICATED);
        registered(tenant);
        RoutedTenant other = tenant("E010", "ACTIVE", null, Tier.DEDICATED);
        when(routing.sameDatabase(tenant)).thenReturn(Arrays.asList(tenant, other));
        when(rows.purge(eq(dataSource), eq(tenant), any(), any())).thenReturn(Collections.singletonMap("account", 3L));

        // Act
        ProvisionPurgeResult result = service.purge("E009", request(ONIV));

        // Assert
        assertThat(result.getMode()).isEqualTo(ProvisionPurgeResult.DELETE_ROWS);
        verify(creator, never()).drop(any());
    }

    @Test
    void shouldRejectUlidKeyMismatchedOnivIdAndTenantNotRemoved() {
        // Arrange
        RoutedTenant active = tenant("E002", "ACTIVE", null, Tier.SHARED);
        RoutedTenant billing = tenant("E003", "SUSPENDED", null, Tier.SHARED);
        RoutedTenant early = tenant("E004", "SUSPENDED", "2027-03-21", Tier.SHARED);
        for (RoutedTenant each : Arrays.asList(active, billing, early)) registered(each);

        // Act
        Throwable ulid = catchThrowable(() -> service.purge(ONIV, request(ONIV)));
        Throwable mismatch = catchThrowable(() -> service.purge("E002", request("01M9WE3WFS9JRMQZXQMCGDGB8K")));
        Throwable notRemoved = catchThrowable(() -> service.purge("E002", request(ONIV)));
        Throwable unpaid = catchThrowable(() -> service.purge("E003", request(ONIV)));
        Throwable tooEarly = catchThrowable(() -> service.purge("E004", request(ONIV)));

        // Assert
        assertThat(ulid).isInstanceOf(TenantDatabaseException.class).hasMessageContaining("bukan ULID");
        assertThat(((TenantDatabaseException) ulid).getStatus()).isEqualTo(400);
        assertThat(mismatch).hasMessageContaining("TENANT_MISMATCH");
        assertThat(notRemoved).hasMessageContaining("TENANT_NOT_REMOVED");
        assertThat(unpaid).hasMessageContaining("TENANT_NOT_REMOVED");
        assertThat(tooEarly).hasMessageContaining("TENANT_NOT_REMOVED");
        verify(rows, never()).purge(any(), any(), any(), any());
    }

    @Test
    void shouldAnswerAlreadyPurgedWhenTenantIsNoLongerRegistered() {
        // Arrange
        when(routing.evict("S001")).thenReturn(Optional.empty());

        // Act
        ProvisionPurgeResult result = service.purge("S001", request(ONIV));

        // Assert
        assertThat(result.getStatus()).isEqualTo(ProvisionPurgeResult.ALREADY_PURGED);
        verify(rows, never()).purge(any(), any(), any(), any());
    }

    private void registered(RoutedTenant tenant) {
        when(routing.evict(tenant.getTenantKey())).thenReturn(Optional.of(tenant));
        when(routing.dataSource(tenant)).thenReturn(dataSource);
        when(routing.sameDatabase(tenant)).thenReturn(Collections.singletonList(tenant));
        // ** versi Consumer memanggil versi list yang di-mock test
        org.mockito.Mockito.doCallRealMethod().when(seeder).purgeFiles(any(DataSource.class), any(RoutedTenant.class),
                any(java.util.function.Consumer.class));
    }

    private static RoutedTenant tenant(String key, String status, String purgeAfter, Tier tier) {
        RegistryTenant registry = new RegistryTenant();
        registry.setTenantKey(key);
        registry.setOnivTenantId(ONIV);
        registry.setStatus(status);
        if (purgeAfter != null) {
            registry.getAttributes().put(TenantPurgeService.REMOVAL, Collections.singletonMap(TenantPurgeService.PURGE_AFTER, purgeAfter));
        }
        DatabasePlacement placement = new DatabasePlacement("n1", tier == Tier.SHARED ? "erp_shared" : "erp_" + key.split("-")[0].toLowerCase(),
                Engine.POSTGRESQL, "db", 5432, tier);
        return new RoutedTenant(registry, placement);
    }

    private static ProvisionPurgeRequest request(String onivTenantId) {
        ProvisionPurgeRequest request = new ProvisionPurgeRequest();
        request.setOnivTenantId(onivTenantId);
        request.setReason("layanan dicabut");
        return request;
    }
}
