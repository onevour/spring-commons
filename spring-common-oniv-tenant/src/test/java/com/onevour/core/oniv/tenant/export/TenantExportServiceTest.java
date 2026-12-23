package com.onevour.core.oniv.tenant.export;

import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.move.MovePurpose;
import com.onevour.core.oniv.tenant.move.TenantDataMover;
import com.onevour.core.oniv.tenant.move.TenantTable;
import com.onevour.core.oniv.tenant.provisioning.NotSupportedException;
import com.onevour.core.oniv.tenant.provisioning.TenantSeeder;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionExportRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionExportResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** ekspor lewat endpoint provisioning: idempoten per export_id, milik tenant itu saja, hook rahasia wajib */
class TenantExportServiceTest {

    @TempDir
    Path folder;

    private final DataSource source = TenantExporterTest.database();
    private final DataSource main = TenantExporterTest.database();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-23T10:00:00Z"), ZoneOffset.UTC);
    private final TenantRouting routing = mock(TenantRouting.class);
    private final DirectExecutor executor = new DirectExecutor();
    private ExportExclusions excluded = ExportExclusions.none().table("sec_session").columns("sec_user", "password_hash", "mfa_secret");

    private final TenantSeeder seeder = new TenantSeeder() {
        @Override
        public ExportExclusions exportExcluded() {
            if (excluded == null) throw new NotSupportedException("export");
            return excluded;
        }

        @Override
        public com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantResult seed(DataSource dataSource, RoutedTenant tenant,
                com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantRequest request) {
            return null;
        }
    };

    private final TenantDataMover mover = new TenantDataMover() {
        @Override
        public List<TenantTable> tables(Connection connection, RoutedTenant tenant, MovePurpose purpose) {
            return Collections.singletonList(TenantTable.rows("parent", "\"company_id\" = ?", Long.valueOf(tenant.getTenantKey())));
        }
    };

    private TenantExportService service;

    @BeforeEach
    void setUp() throws Exception {
        TenantExporterTest.schema(source);
        TenantExporterTest.fill(source, 7L, 3);
        TenantExporterTest.fill(source, 8L, 2);
        when(routing.evict("7")).thenReturn(Optional.of(TenantExporterTest.tenant("7")));
        when(routing.evict("8")).thenReturn(Optional.of(TenantExporterTest.tenant("8")));
        when(routing.dataSource(any(RoutedTenant.class))).thenReturn(source);
        service = new TenantExportService(routing, seeder,
                new TenantExporter(TenantExporterTest.H2, mover, new LocalExportStorage(folder), "HR", clock),
                new ExportStore(main), executor, null, clock);
    }

    @Test
    void shouldRunExportOnceAndServeZipForSameTenantOnly() throws Exception {
        // Act: dua kali POST dengan export_id sama
        ProvisionExportResult first = service.start("7", request("exp-7-000001"));
        ProvisionExportResult again = service.start("7", request("exp-7-000001"));

        // Assert
        assertThat(executor.runs).isEqualTo(1);
        assertThat(first.getStatus()).isEqualTo(ProvisionExportResult.READY);
        assertThat(again.getStatus()).isEqualTo(ProvisionExportResult.READY);
        assertThat(again.getRows()).isEqualTo(3L);
        assertThat(again.getSizeBytes()).isPositive();
        try (InputStream in = service.open("7", "exp-7-000001")) {
            assertThat(TenantExporterTest.unzip(in.readAllBytes()).get("tables/001-parent.csv")).contains("7000001").doesNotContain("8000001");
        }
        // ** tenant lain tidak bisa membaca / menimpa ekspor ini
        assertThatThrownBy(() -> service.status("8", "exp-7-000001")).isInstanceOf(TenantDatabaseException.class)
                .hasMessageContaining("tidak ada");
        assertThatThrownBy(() -> service.start("8", request("exp-7-000001"))).hasMessageContaining("EXPORT_MISMATCH");
    }

    @Test
    void shouldRefuseWithoutSecretHookOrWithWrongOwnerOrBadId() {
        assertThatThrownBy(() -> service.start("7", request("x"))).hasMessageContaining("export_id");
        ProvisionExportRequest other = request("exp-7-000002");
        other.setOnivTenantId("01OTHER0000000000000000000");
        assertThatThrownBy(() -> service.start("7", other)).hasMessageContaining("TENANT_MISMATCH");
        excluded = null;
        assertThatThrownBy(() -> service.start("7", request("exp-7-000003"))).isInstanceOf(NotSupportedException.class);
        assertThat(executor.runs).isZero();
    }

    @Test
    void shouldDeleteOneExportAndAllExportsOfTenantOnPurge() throws Exception {
        // Arrange
        service.start("7", request("exp-7-000004"));
        service.start("7", request("exp-7-000005"));
        service.start("8", request("exp-8-000001"));

        // Act
        service.delete("7", "exp-7-000004");
        service.deleteAll("7");

        // Assert
        assertThat(folder.resolve("exports/HR/7")).doesNotExist();
        assertThat(Files.exists(folder.resolve("exports/HR/8/exp-8-000001.zip"))).isTrue();
        assertThatThrownBy(() -> service.status("7", "exp-7-000005")).isInstanceOf(TenantDatabaseException.class);
        assertThat(service.status("8", "exp-8-000001").getStatus()).isEqualTo(ProvisionExportResult.READY);
    }

    @Test
    void shouldMarkFailedAndAllowRetry() throws Exception {
        // Arrange: tabel hilang = gagal
        TenantExporterTest.execute(source, "ALTER TABLE \"parent\" RENAME TO \"parent_old\"");

        // Act
        ProvisionExportResult failed = service.start("7", request("exp-7-000006"));
        TenantExporterTest.execute(source, "ALTER TABLE \"parent_old\" RENAME TO \"parent\"");
        ProvisionExportResult retried = service.start("7", request("exp-7-000006"));

        // Assert
        assertThat(failed.getStatus()).isEqualTo(ProvisionExportResult.FAILED);
        assertThat(failed.getError()).contains("gagal");
        assertThat(retried.getStatus()).isEqualTo(ProvisionExportResult.READY);
    }

    @Test
    void shouldQueueSecondExportWhileOneRunsAndPickItUpAfterRestart() throws Exception {
        // Arrange: pelari belum menjalankan apa pun (tugas ditahan), lalu instance "restart" dengan pelari baru
        HeldExecutor held = new HeldExecutor();
        ExportStore store = new ExportStore(main);
        TenantExportService first = new TenantExportService(routing, seeder,
                new TenantExporter(TenantExporterTest.H2, mover, new LocalExportStorage(folder), "HR", clock), store, held, null, clock);

        // Act
        ProvisionExportResult running = first.start("7", request("exp-7-000101"));
        ProvisionExportResult queued = first.start("8", request("exp-8-000101"));
        TenantExportService restarted = new TenantExportService(routing, seeder,
                new TenantExporter(TenantExporterTest.H2, mover, new LocalExportStorage(folder), "HR", Clock.offset(clock, Duration.ofMinutes(11))),
                store, executor, null, Clock.offset(clock, Duration.ofMinutes(11)));
        restarted.pump();

        // Assert: satu berjalan per aplikasi; antrean tersimpan dan dijalankan pelari baru (yang lama dianggap mati)
        assertThat(running.getStatus()).isEqualTo(ProvisionExportResult.RUNNING);
        assertThat(queued.getStatus()).isEqualTo(ProvisionExportResult.QUEUED);
        assertThat(held.tasks).hasSize(1);
        assertThat(restarted.status("7", "exp-7-000101").getStatus()).isEqualTo(ProvisionExportResult.READY);
        assertThat(restarted.status("8", "exp-8-000101").getStatus()).isEqualTo(ProvisionExportResult.READY);
    }

    @Test
    void shouldFailWithoutRetryLoopWhenExportExceedsSizeLimit() {
        // Arrange: batas 200 byte, ZIP pasti lebih besar
        TenantExportService limited = new TenantExportService(routing, seeder,
                new TenantExporter(TenantExporterTest.H2, mover, new LocalExportStorage(folder), "HR", clock, 200, true),
                new ExportStore(main), executor, null, clock);

        // Act
        ProvisionExportResult result = limited.start("7", request("exp-7-000201"));

        // Assert: tidak ada file setengah jadi
        assertThat(result.getStatus()).isEqualTo(ProvisionExportResult.FAILED);
        assertThat(result.getError()).startsWith(ExportTooLargeException.CODE);
        assertThat(folder.resolve("exports/HR/7/exp-7-000201.zip")).doesNotExist();
    }

    @Test
    void shouldSplitLargeExportIntoPartsThatEachOpenAsZipWithManifestInLastPart() throws Exception {
        // Arrange: 20.000 baris, batas part dari oniv 32 KB
        DataSource big = TenantExporterTest.database();
        TenantExporterTest.schema(big);
        TenantExporterTest.fill(big, 9L, 20_000);
        when(routing.dataSource(any(RoutedTenant.class))).thenReturn(big);
        when(routing.evict("9")).thenReturn(Optional.of(TenantExporterTest.tenant("9")));
        ProvisionExportRequest r = request("exp-9-000301");
        r.setPartBytes(32_768L);
        r.setFileName("oniv-hr-HO-2026-12-24");

        // Act
        ProvisionExportResult result = service.start("9", r);

        // Assert: tiap part ZIP utuh (bisa dibuka sendiri), baris tidak hilang / ganda, manifest di part terakhir
        assertThat(result.getStatus()).isEqualTo(ProvisionExportResult.READY);
        assertThat(result.getParts()).isGreaterThan(1);
        java.util.Set<String> ids = new java.util.HashSet<>();
        int rows = 0;
        java.util.Map<String, String> last = null;
        for (int part = 1; part <= result.getParts(); part++) {
            byte[] bytes;
            try (InputStream in = service.storage().open(service.partKey("9", "exp-9-000301", part))) {
                bytes = in.readAllBytes();
            }
            // ** deflater menahan sebagian data terkompresi: part bisa lewat batas sedikit, tidak berlipat
            assertThat((long) bytes.length).isLessThanOrEqualTo(32_768L + 65_536L);
            last = TenantExporterTest.unzip(bytes);
            for (java.util.Map.Entry<String, String> entry : last.entrySet()) {
                if (!entry.getKey().matches("tables/001-parent(-\\d+)?\\.csv")) continue;
                String[] lines = entry.getValue().split("\\r?\\n");
                assertThat(lines[0]).endsWith("id,company_id,name,amount,active,photo");
                for (int i = 1; i < lines.length; i++) {
                    rows++;
                    ids.add(lines[i].substring(0, lines[i].indexOf(',')));
                }
            }
        }
        assertThat(rows).isEqualTo(20_000);
        assertThat(ids).hasSize(20_000);
        assertThat(last).containsKey("manifest.json");
        assertThat(last.get("manifest.json")).contains("\"parts\"");
        // ** manifest menyebut part dengan nama file yang diterima pelanggan dari oniv
        assertThat(last.get("manifest.json")).contains("\"file\" : \"oniv-hr-HO-2026-12-24.zip\"")
                .contains("\"file\" : \"oniv-hr-HO-2026-12-24-part2.zip\"").doesNotContain("exp-9-000301.part");
        // ** nama part tidak bisa sama dengan ekspor lain (export_id tanpa titik)
        assertThat(service.partKey("9", "exp-9-000301", 2)).isEqualTo("exports/HR/9/exp-9-000301.part2.zip");
        assertThatThrownBy(() -> service.partKey("9", "exp-9-000301", result.getParts() + 1)).hasMessageContaining("tidak punya part");

        // ** hapus = semua part hilang
        service.delete("9", "exp-9-000301");
        try (java.util.stream.Stream<Path> files = Files.walk(folder)) {
            assertThat(files.filter(Files::isRegularFile).filter(f -> f.getFileName().toString().startsWith("exp-9-000301"))).isEmpty();
        }
    }

    @Test
    void shouldFailWithoutRetryWhenStorageHasNoSpaceForTheEstimate() throws Exception {
        // Arrange: perkiraan 1 GB, ruang kosong 10 MB
        LocalExportStorage full = new LocalExportStorage(folder) {
            @Override
            public long usableBytes() {
                return 10L * 1024 * 1024;
            }
        };
        TenantExportService limited = new TenantExportService(routing, seeder,
                new TenantExporter(TenantExporterTest.H2, mover, full, "HR", clock), new ExportStore(main), executor, null, clock);
        limited.setSizes(size(1024L * 1024 * 1024));

        // Act
        ProvisionExportResult result = limited.start("7", request("exp-7-000401"));

        // Assert: oniv tidak mengulang otomatis; gagal biasa tetap boleh diulang
        assertThat(result.getStatus()).isEqualTo(ProvisionExportResult.FAILED);
        assertThat(result.getError()).startsWith(ExportNoSpaceException.CODE);
        assertThat(result.getRetryable()).isFalse();
        assertThat(ProvisionExportResult.retryable("ekspor gagal: koneksi putus")).isTrue();
        assertThat(ProvisionExportResult.retryable(ExportTooLargeException.CODE + ": 3 GB")).isFalse();
    }

    @Test
    void shouldStopExportThatRunsPastMaxDurationAndLeaveNoFile() throws Exception {
        // Arrange: jam maju 1 menit tiap dibaca, batas 2 menit
        DataSource big = TenantExporterTest.database();
        TenantExporterTest.schema(big);
        TenantExporterTest.fill(big, 9L, 25_000);
        when(routing.dataSource(any(RoutedTenant.class))).thenReturn(big);
        when(routing.evict("9")).thenReturn(Optional.of(TenantExporterTest.tenant("9")));
        Clock moving = new Clock() {
            private long now = clock.millis();

            @Override
            public java.time.ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public synchronized Instant instant() {
                now += 60_000;
                return Instant.ofEpochMilli(now);
            }
        };
        TenantExportService slow = new TenantExportService(routing, seeder,
                new TenantExporter(TenantExporterTest.H2, mover, new LocalExportStorage(folder), "HR", moving), new ExportStore(main), executor, null, moving);
        slow.setMaxDuration(Duration.ofMinutes(2));

        // Act
        ProvisionExportResult result = slow.start("9", request("exp-9-000501"));

        // Assert
        assertThat(result.getStatus()).isEqualTo(ProvisionExportResult.FAILED);
        assertThat(result.getError()).startsWith(ExportTimeoutException.CODE);
        assertThat(result.getRetryable()).isFalse();
        assertThat(folder.resolve("exports/HR/9/exp-9-000501.zip")).doesNotExist();
    }

    @Test
    void shouldRunSmallExportBeforeOlderLargeOneButNotPastTheAgingLimit() {
        // Arrange: besar (10 GB) masuk lebih dulu, kecil (1 MB) 1 menit kemudian; batas tunda 1 jam
        ExportStore store = new ExportStore(main);
        long t0 = clock.millis();
        store.enqueue("exp-1-big00001", "1", "01A", t0, null, null, 10L * 1024 * 1024 * 1024);
        store.enqueue("exp-2-small0001", "2", "01B", t0 + 60_000, null, null, 1024L * 1024);

        // Act + Assert: kecil lebih dulu
        assertThat(store.claimNext("r1", t0 + 120_000)).map(ExportStore.Export::getExportId).contains("exp-2-small0001");
        store.failed("exp-2-small0001", "selesai", t0 + 130_000);

        // ** kecil yang datang 2 jam setelah yang besar tidak menyalip lagi (besar sudah menunggu melewati batas tunda)
        store.enqueue("exp-3-small0002", "3", "01C", t0 + Duration.ofHours(2).toMillis(), null, null, 1024L);
        assertThat(store.claimNext("r1", t0 + Duration.ofHours(2).toMillis())).map(ExportStore.Export::getExportId).contains("exp-1-big00001");
    }

    private static com.onevour.core.oniv.tenant.provisioning.TenantSizeService size(long bytes) {
        com.onevour.core.oniv.tenant.provisioning.TenantSizeService sizes = mock(com.onevour.core.oniv.tenant.provisioning.TenantSizeService.class);
        com.onevour.core.oniv.tenant.provisioning.payload.TenantSizeResult result = new com.onevour.core.oniv.tenant.provisioning.payload.TenantSizeResult();
        result.setBytes(bytes);
        when(sizes.size(any())).thenReturn(result);
        return sizes;
    }

    @Test
    void shouldIgnoreUnsafeFileNameFromOniv() {
        assertThat(TenantExportService.fileName("oniv-erp-CB1-2026-12-24.zip")).isEqualTo("oniv-erp-CB1-2026-12-24");
        assertThat(TenantExportService.fileName("../etc/passwd")).isNull();
        assertThat(TenantExportService.fileName("a\"b")).isNull();
        assertThat(TenantExportService.fileName(null)).isNull();
    }

    private static ProvisionExportRequest request(String id) {
        ProvisionExportRequest r = new ProvisionExportRequest();
        r.setExportId(id);
        r.setOnivTenantId("01M9SWEEK98DV3SVT9CEW8FTHT");
        return r;
    }

    /** menyimpan tugas tanpa menjalankannya (pelari sibuk / mati) */
    static final class HeldExecutor extends AbstractExecutorService {
        final List<Runnable> tasks = new ArrayList<>();

        @Override
        public void execute(Runnable command) {
            tasks.add(command);
        }

        @Override
        public void shutdown() {
        }

        @Override
        public List<Runnable> shutdownNow() {
            return new ArrayList<>();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }

    /** menjalankan tugas langsung di thread pemanggil */
    static final class DirectExecutor extends AbstractExecutorService {
        int runs;

        @Override
        public void execute(Runnable command) {
            runs++;
            command.run();
        }

        @Override
        public void shutdown() {
        }

        @Override
        public List<Runnable> shutdownNow() {
            return new ArrayList<>();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }
}
