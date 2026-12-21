package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.DatabasePlacement;
import com.onevour.core.oniv.tenant.Engine;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantPools;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.Tier;
import com.onevour.core.oniv.tenant.move.DeleteProgress;
import com.onevour.core.oniv.tenant.move.TenantRows;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionPurgeRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionPurgeResult;
import com.onevour.core.registry.model.RegistryTenant;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** purge sebagai job: satu pelari, PURGING selama berjalan, gagal bisa dilanjutkan, job mati diambil instance lain */
class TenantPurgeJobTest {

    private static final String ONIV = "01M9SWEEK98DV3SVT9CEW8FTHT";

    private final TenantRouting routing = mock(TenantRouting.class);
    private final TenantPools pools = mock(TenantPools.class);
    private final TenantDatabaseCreator creator = mock(TenantDatabaseCreator.class);
    private final TenantRows rows = mock(TenantRows.class);
    private final TenantSeeder seeder = mock(TenantSeeder.class);
    private final DataSource dataSource = mock(DataSource.class);
    private final DataSource main = database();
    private final PurgeStore store = new PurgeStore(main);
    private final ExecutorService executor = Executors.newFixedThreadPool(2);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-21T10:00:00Z"), ZoneOffset.UTC);
    private final RoutedTenant tenant = tenant();

    @AfterEach
    void stop() {
        executor.shutdownNow();
    }

    @Test
    void shouldFinishSmallPurgeWithinOneCallAndNotRunItAgain() {
        // Arrange
        registered();
        AtomicInteger runs = new AtomicInteger();
        when(rows.purge(eq(dataSource), eq(tenant), any(), any())).thenAnswer(i -> {
            runs.incrementAndGet();
            DeleteProgress progress = i.getArgument(2);
            progress.deleted("account", 68, true);
            return Collections.singletonMap("account", 68L);
        });
        TenantPurgeService service = service(Duration.ofSeconds(5));

        // Act
        ProvisionPurgeResult first = service.purge("S001", request());
        ProvisionPurgeResult again = service.purge("S001", request());

        // Assert
        assertThat(first.getStatus()).isEqualTo(ProvisionPurgeResult.PURGED);
        assertThat(first.getTables()).containsEntry("account", 68L);
        assertThat(first.getRows()).isEqualTo(68);
        assertThat(again.getStatus()).isEqualTo(ProvisionPurgeResult.PURGED);
        assertThat(runs.get()).isEqualTo(1);
    }

    @Test
    void shouldAnswerPurgingWhileRunningAndStartOnlyOneJob() throws Exception {
        // Arrange: hapus baris tertahan sampai latch dilepas
        registered();
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger runs = new AtomicInteger();
        when(rows.purge(eq(dataSource), eq(tenant), any(), any())).thenAnswer(i -> {
            runs.incrementAndGet();
            DeleteProgress progress = i.getArgument(2);
            progress.deleted("account", 5_000, false);
            release.await(10, TimeUnit.SECONDS);
            progress.deleted("account", 10, true);
            return Collections.singletonMap("account", 5_010L);
        });
        TenantPurgeService service = service(Duration.ofMillis(200));

        // Act
        ProvisionPurgeResult first = service.purge("S001", request());
        ProvisionPurgeResult second = service.purge("S001", request());
        release.countDown();
        ProvisionPurgeResult done = await(service, "S001");

        // Assert
        assertThat(first.getStatus()).isEqualTo(ProvisionPurgeResult.PURGING);
        assertThat(first.getStage()).isEqualTo(PurgeJob.STAGE_DELETING);
        assertThat(first.getTables()).containsEntry("account", 5_000L);
        assertThat(second.getStatus()).isEqualTo(ProvisionPurgeResult.PURGING);
        assertThat(done.getStatus()).isEqualTo(ProvisionPurgeResult.PURGED);
        assertThat(done.getRows()).isEqualTo(5_010);
        assertThat(runs.get()).isEqualTo(1);
    }

    @Test
    void shouldReportFailureAndContinueOnNextCall() {
        // Arrange: percobaan pertama gagal setelah tabel journal selesai
        registered();
        AtomicInteger runs = new AtomicInteger();
        Map<String, Boolean> skipped = new LinkedHashMap<>();
        when(rows.purge(eq(dataSource), eq(tenant), any(), any())).thenAnswer(i -> {
            DeleteProgress progress = i.getArgument(2);
            if (runs.incrementAndGet() == 1) {
                progress.deleted("journal", 7, true);
                throw new IllegalStateException("koneksi putus");
            }
            skipped.put("journal", progress.done("journal"));
            progress.deleted("account", 3, true);
            return Collections.singletonMap("account", 3L);
        });
        TenantPurgeService service = service(Duration.ofSeconds(5));

        // Act
        Throwable failed = catchThrowable(() -> service.purge("S001", request()));
        ProvisionPurgeResult status = service.status("S001").orElseThrow();
        ProvisionPurgeResult retried = service.purge("S001", request());

        // Assert: tabel yang sudah selesai tidak dihapus ulang, hitungan baris tetap
        assertThat(((TenantDatabaseException) failed).getStatus()).isEqualTo(500);
        assertThat(status.getStatus()).isEqualTo(ProvisionPurgeResult.FAILED);
        assertThat(status.getError()).contains("koneksi putus");
        assertThat(retried.getStatus()).isEqualTo(ProvisionPurgeResult.PURGED);
        assertThat(skipped).containsEntry("journal", true);
        assertThat(retried.getTables()).containsEntry("journal", 7L).containsEntry("account", 3L);
    }

    @Test
    void shouldResumeJobWhoseRunnerStoppedOnAnotherInstance() throws Exception {
        // Arrange: instance lain mengklaim lalu mati (heartbeat basi 11 menit)
        registered();
        PurgeJob dead = new PurgeJob();
        dead.setTenantKey("S001");
        dead.setOnivTenantId(ONIV);
        dead.setPurgeAfter("2026-12-21");
        dead.setOwner("mati");
        assertThat(store.claim(dead, clock.millis() - Duration.ofMinutes(11).toMillis())).isTrue();
        when(rows.purge(eq(dataSource), eq(tenant), any(), any())).thenReturn(Collections.singletonMap("account", 1L));
        TenantPurgeService service = service(Duration.ofSeconds(5));

        // Act
        service.resumeStale();
        ProvisionPurgeResult done = await(service, "S001");

        // Assert
        assertThat(done.getStatus()).isEqualTo(ProvisionPurgeResult.PURGED);
    }

    @Test
    void shouldNotTakeOverJobWithFreshHeartbeat() {
        // Arrange: instance lain sedang berjalan (heartbeat sekarang)
        registered();
        PurgeJob running = new PurgeJob();
        running.setTenantKey("S001");
        running.setOnivTenantId(ONIV);
        running.setPurgeAfter("2026-12-21");
        running.setOwner("hidup");
        store.claim(running, clock.millis());
        TenantPurgeService service = service(Duration.ofSeconds(5));

        // Act
        ProvisionPurgeResult answer = service.purge("S001", request());
        service.resumeStale();

        // Assert
        assertThat(answer.getStatus()).isEqualTo(ProvisionPurgeResult.PURGING);
        assertThat(store.find("S001").orElseThrow().getOwner()).isEqualTo("hidup");
    }

    @Test
    void shouldRefusePurgeWhenArchiveIsRequiredButNotConfigured() {
        // Arrange: prod tanpa arsip
        registered();
        TenantPurgeService service = new TenantPurgeService(routing, pools, creator, rows, seeder, clock, null, store, executor,
                null, true, Duration.ofSeconds(1));

        // Act
        Throwable refused = catchThrowable(() -> service.purge("S001", request()));

        // Assert
        assertThat(((TenantDatabaseException) refused).getStatus()).isEqualTo(409);
        assertThat(refused).hasMessageContaining("ARCHIVE_REQUIRED");
        assertThat(store.find("S001")).isEmpty();
    }

    @Test
    void shouldStartFreshProgressWhenTenantIsRemovedAgainLater() {
        // Arrange: purge lama selesai untuk pencabutan 2026-06-01; tenant dibuat ulang lalu dicabut lagi
        registered();
        PurgeJob old = new PurgeJob();
        old.setTenantKey("S001");
        old.setOnivTenantId(ONIV);
        old.setPurgeAfter("2026-06-01");
        old.setOwner("lama");
        store.claim(old, clock.millis());
        store.progress("S001", "lama", clock::millis).deleted("account", 99, true);
        store.finish("S001", "lama", ProvisionPurgeResult.DELETE_ROWS, clock.millis());
        when(rows.purge(eq(dataSource), eq(tenant), any(), any())).thenAnswer(i -> {
            DeleteProgress progress = i.getArgument(2);
            assertThat(progress.done("account")).isFalse();
            progress.deleted("account", 2, true);
            return Collections.singletonMap("account", 2L);
        });
        TenantPurgeService service = service(Duration.ofSeconds(5));

        // Act
        ProvisionPurgeResult result = service.purge("S001", request());

        // Assert
        assertThat(result.getStatus()).isEqualTo(ProvisionPurgeResult.PURGED);
        assertThat(result.getTables()).containsEntry("account", 2L);
    }

    private TenantPurgeService service(Duration wait) {
        return new TenantPurgeService(routing, pools, creator, rows, seeder, clock, null, store, executor, null, false, wait);
    }

    private static ProvisionPurgeResult await(TenantPurgeService service, String key) throws InterruptedException {
        for (int i = 0; i < 100; i++) {
            ProvisionPurgeResult status = service.status(key).orElseThrow();
            if (!ProvisionPurgeResult.PURGING.equals(status.getStatus())) return status;
            Thread.sleep(50);
        }
        throw new AssertionError("job purge tidak selesai");
    }

    private void registered() {
        when(routing.evict("S001")).thenReturn(Optional.of(tenant));
        when(routing.dataSource(tenant)).thenReturn(dataSource);
        when(routing.sameDatabase(tenant)).thenReturn(Collections.singletonList(tenant));
    }

    private static RoutedTenant tenant() {
        RegistryTenant registry = new RegistryTenant();
        registry.setTenantKey("S001");
        registry.setOnivTenantId(ONIV);
        registry.setStatus("SUSPENDED");
        registry.getAttributes().put(TenantPurgeService.REMOVAL, Collections.singletonMap(TenantPurgeService.PURGE_AFTER, "2026-12-21"));
        return new RoutedTenant(registry, new DatabasePlacement("n1", "erp_shared", Engine.POSTGRESQL, "db", 5432, Tier.SHARED));
    }

    private static ProvisionPurgeRequest request() {
        ProvisionPurgeRequest request = new ProvisionPurgeRequest();
        request.setOnivTenantId(ONIV);
        request.setReason("layanan dicabut");
        return request;
    }

    private static DataSource database() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new JdbcTemplate(db).execute("SELECT 1");
        return db;
    }
}
