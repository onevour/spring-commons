package com.onevour.core.oniv.tenant.export;

import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantContext;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.provisioning.NotSupportedException;
import com.onevour.core.oniv.tenant.provisioning.TenantFile;
import com.onevour.core.oniv.tenant.provisioning.TenantFileStore;
import com.onevour.core.oniv.tenant.provisioning.TenantSeeder;
import com.onevour.core.oniv.tenant.provisioning.TenantSizeService;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionExportRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionExportResult;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Ekspor data tenant untuk pelanggan (oniv-account job EXPORT): POST mulai di belakang dan langsung menjawab RUNNING,
 * GET membaca status, GET file mengalirkan ZIP, DELETE menghapusnya. Berlaku untuk tenant aktif, read-only, maupun
 * ditangguhkan (tutup): baris dibaca dengan syarat tenant yang sama dengan purge. Kolom rahasia dari
 * {@link TenantSeeder#exportExcluded()}; aplikasi tanpa hook = 404 NOT_IMPLEMENTED (tidak ada ekspor berisi rahasia).
 * <p>
 * Antrean: permintaan dicatat QUEUED di {@link ExportStore} (tidak hilang saat restart); satu ekspor berjalan per
 * aplikasi (semua instance), sisanya menunggu. Pompa antrean jalan saat ada permintaan, saat ekspor selesai, dan berkala
 * ({@link #schedule}). Sebelum menulis: perkiraan ukuran tenant ({@link TenantSizeService}) dibandingkan batas
 * {@link TenantExporter#getMaxBytes()} dan ruang kosong storage; ZIP juga berhenti bila melewati batas saat ditulis.
 */
@Slf4j
public class TenantExportService {

    private static final Pattern EXPORT_ID = Pattern.compile("[A-Za-z0-9-]{8,64}");
    private static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,119}");

    private final TenantRouting routing;

    private final TenantSeeder seeder;

    private final TenantExporter exporter;

    private final ExportStore store;

    private final ExecutorService executor;

    private final TenantFileStore files;

    private final Clock clock;

    private final String runner = UUID.randomUUID().toString();

    /** perkiraan ukuran tenant sebelum mulai; null = hanya batas saat menulis */
    private TenantSizeService sizes;

    /** ruang kosong minimum yang disisakan di storage lokal setelah ekspor */
    static final long SPACE_RESERVE = 512L * 1024 * 1024;

    /** batas waktu satu ekspor; lewat = EXPORT_TIMEOUT supaya antrean tenant lain jalan */
    private Duration maxDuration = Duration.ofHours(3);

    public TenantExportService(TenantRouting routing, TenantSeeder seeder, TenantExporter exporter, ExportStore store,
                               ExecutorService executor, TenantFileStore files, Clock clock) {
        this.routing = Objects.requireNonNull(routing, "routing");
        this.seeder = Objects.requireNonNull(seeder, "seeder");
        // ** null = tidak ada tempat ekspor (prod tanpa bean TenantExportStorage): 404 NOT_IMPLEMENTED
        this.exporter = exporter;
        this.store = Objects.requireNonNull(store, "store");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.files = files;
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public void setSizes(TenantSizeService sizes) {
        this.sizes = sizes;
    }

    public void setMaxDuration(Duration maxDuration) {
        this.maxDuration = Objects.requireNonNull(maxDuration, "maxDuration");
    }

    /** pompa antrean berkala (ekspor yang tertinggal setelah restart / instance mati) */
    public void schedule(ScheduledExecutorService scheduler, Duration every) {
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                pump();
            } catch (RuntimeException e) {
                log.warn("antrean ekspor gagal dibaca: {}", e.getMessage());
            }
        }, every.toMillis(), every.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** catat (atau lanjutkan) ekspor; ekspor QUEUED / RUNNING / READY = status yang ada (idempoten), FAILED = antre lagi */
    public ProvisionExportResult start(String tenantKey, ProvisionExportRequest request) {
        if (request == null || request.getExportId() == null || !EXPORT_ID.matcher(request.getExportId()).matches()) {
            throw new TenantDatabaseException(400, "export_id wajib diisi (8-64 huruf / angka / '-')");
        }
        RoutedTenant tenant = tenant(tenantKey, request.getOnivTenantId());
        exporter();
        ExportExclusions excluded = seeder.exportExcluded();
        if (excluded == null) throw new NotSupportedException("export");
        String exportId = request.getExportId();
        Optional<ExportStore.Export> existing = store.find(exportId);
        if (existing.isPresent() && !tenant.getTenantKey().equals(existing.get().getTenantKey())) {
            throw new TenantDatabaseException(409, "EXPORT_MISMATCH: ekspor " + exportId + " milik tenant lain");
        }
        Long maxBytes = request.getMaxBytes() == null || request.getMaxBytes() < 0 ? null : request.getMaxBytes();
        Long partBytes = request.getPartBytes() == null || request.getPartBytes() < 0 ? null : request.getPartBytes();
        Long estimate = existing.isPresent() ? existing.get().getEstimateBytes() : estimate(tenant.getTenantKey());
        store.enqueue(exportId, tenant.getTenantKey(), tenant.getTenant().getOnivTenantId(), clock.millis(), maxBytes, partBytes, estimate,
                fileName(request.getFileName()));
        pump();
        return store.find(exportId).map(ExportStore.Export::result)
                .orElseThrow(() -> new IllegalStateException("ekspor " + exportId + " hilang"));
    }

    public ProvisionExportResult status(String tenantKey, String exportId) {
        return own(tenantKey, exportId).result();
    }

    /** isi ZIP ekspor READY (part pertama); pemanggil menutup stream */
    public InputStream open(String tenantKey, String exportId) throws IOException {
        return exporter().getStorage().open(partKey(tenantKey, exportId, 1));
    }

    /** tempat file ekspor (untuk unduhan) */
    public TenantExportStorage storage() {
        return exporter().getStorage();
    }

    /** key part ke-n ekspor READY; 404 bila part di luar 1..parts */
    public String partKey(String tenantKey, String exportId, int part) {
        ExportStore.Export export = own(tenantKey, exportId);
        if (!ProvisionExportResult.READY.equals(export.getStatus())) {
            throw new TenantDatabaseException(409, "EXPORT_NOT_READY: ekspor " + exportId + " " + export.getStatus());
        }
        if (part < 1 || part > export.getParts()) {
            throw new TenantDatabaseException(404, "ekspor " + exportId + " tidak punya part " + part + " (ada " + export.getParts() + ")");
        }
        return part == 1 && export.getStorageKey() != null ? export.getStorageKey() : exporter().part(export.getTenantKey(), exportId, part);
    }

    /**
     * tautan langsung ke part di storage (bucket) yang berlaku {@code ttl}; kosong = storage tidak mendukung (lokal),
     * pemanggil mengalirkan lewat {@link #partKey} + storage.
     */
    public Optional<java.net.URI> link(String tenantKey, String exportId, int part, Duration ttl, String filename) {
        return exporter().getStorage().presign(partKey(tenantKey, exportId, part), ttl, filename);
    }

    /** hapus semua part + catatan ekspor; yang sudah tidak ada = selesai */
    public void delete(String tenantKey, String exportId) throws IOException {
        Optional<ExportStore.Export> export = store.find(exportId).filter(e -> sameTenant(tenantKey, e));
        if (!export.isPresent()) return;
        // ** ekspor gagal / lama tidak menyimpan jumlah part: hapus sampai part yang tidak ada
        int parts = Math.max(export.get().getParts(), 1);
        for (String key : exporter().parts(export.get().getTenantKey(), exportId, parts)) exporter().getStorage().deleteAll(key);
        store.delete(exportId);
        log.info("ekspor tenant {} dihapus ({}, {} part)", export.get().getTenantKey(), exportId, parts);
    }

    /** hapus semua ekspor tenant (purge: tidak ada salinan data pelanggan setelah purge) */
    public void deleteAll(String tenantKey) throws IOException {
        if (exporter == null) return;
        exporter.getStorage().deleteAll(exporter.prefix(tenantKey));
        store.deleteByTenant(tenantKey);
    }

    /** jalankan antrean berikutnya bila tidak ada ekspor lain yang berjalan di aplikasi ini */
    public synchronized void pump() {
        if (exporter == null) return;
        Optional<ExportStore.Export> next = store.claimNext(runner, clock.millis());
        if (!next.isPresent()) return;
        ExportStore.Export export = next.get();
        log.info("ekspor tenant {} dimulai ({})", export.getTenantKey(), export.getExportId());
        executor.submit(() -> {
            try {
                run(export);
            } finally {
                pump();
            }
        });
    }

    private void run(ExportStore.Export export) {
        String key = export.getTenantKey();
        String exportId = export.getExportId();
        long deadline = clock.millis() + maxDuration.toMillis();
        try {
            RoutedTenant tenant = routing.evict(key).filter(t -> key.equals(t.getTenantKey()))
                    .orElseThrow(() -> new IllegalStateException("tenant " + key + " tidak terdaftar di registry"));
            ExportExclusions excluded = seeder.exportExcluded();
            if (excluded == null) throw new NotSupportedException("export");
            Runnable heartbeat = () -> {
                long now = clock.millis();
                if (now > deadline) throw new ExportTimeoutException(maxDuration);
                if (!store.heartbeat(exportId, runner, now)) throw new IllegalStateException("ekspor " + exportId + " diambil pelari lain");
            };
            long maxBytes = export.getMaxBytes() != null ? export.getMaxBytes() : exporter.getMaxBytes();
            long partBytes = export.getPartBytes() != null ? export.getPartBytes() : exporter.getPartBytes();
            Long estimate = checkSize(key, maxBytes);
            heartbeat.run();
            DataSource dataSource = routing.dataSource(tenant);
            Consumer<Consumer<TenantFile>> list = files == null ? null : sink -> TenantContext.run(key, () -> seeder.purgeFiles(dataSource, tenant, sink));
            ExportOptions options = new ExportOptions(maxBytes, partBytes, estimate, export.getFileName());
            TenantExporter.Result result = TenantContext.call(key, () -> exporter.export(dataSource, tenant, exportId, excluded, list, files,
                    heartbeat, options));
            store.ready(exportId, result.getKey(), result, clock.millis());
        } catch (RuntimeException e) {
            log.warn("ekspor tenant {} gagal ({}): {}", key, exportId, e.getMessage(), e);
            store.failed(exportId, e.getMessage(), clock.millis());
        }
    }

    /** nama file dari oniv tanpa ".zip"; huruf / angka / '.' / '_' / '-' saja, selain itu diabaikan (nama internal) */
    static String fileName(String requested) {
        if (requested == null) return null;
        String name = requested.endsWith(".zip") ? requested.substring(0, requested.length() - 4) : requested;
        return FILE_NAME.matcher(name).matches() ? name : null;
    }

    /** perkiraan ukuran data tenant; null = tidak ada {@link TenantSizeService} atau tidak terbaca */
    private Long estimate(String key) {
        if (sizes == null) return null;
        try {
            return sizes.size(key).getBytes();
        } catch (RuntimeException e) {
            log.warn("ekspor tenant {}: ukuran tidak terbaca, batas dijaga saat menulis: {}", key, e.getMessage());
            return null;
        }
    }

    /**
     * perkiraan ukuran tenant di atas batas = {@link ExportTooLargeException}; storage lokal tanpa ruang untuk perkiraan
     * itu (+ cadangan) = {@link ExportNoSpaceException}. Ukuran tidak bisa diukur = lanjut (batas tetap dijaga saat
     * menulis). Hasil = perkiraan (untuk pilihan konsistensi).
     */
    private Long checkSize(String key, long max) {
        Long estimate = estimate(key);
        if (estimate == null) return null;
        if (max > 0 && estimate > max) throw new ExportTooLargeException(max, estimate);
        long usable = exporter.getStorage().usableBytes();
        if (usable >= 0 && usable < estimate + SPACE_RESERVE) {
            throw new ExportNoSpaceException("ruang kosong tempat ekspor " + ExportTooLargeException.gb(usable) + ", perkiraan ekspor "
                    + ExportTooLargeException.gb(estimate));
        }
        return estimate;
    }

    private TenantExporter exporter() {
        if (exporter == null) throw new NotSupportedException("export");
        return exporter;
    }

    private RoutedTenant tenant(String id, String onivTenantId) {
        RoutedTenant tenant = routing.evict(id).filter(t -> id.equals(t.getTenantKey()))
                .orElseThrow(() -> new TenantDatabaseException(404, "tenant " + id + " tidak terdaftar di registry"));
        String owner = tenant.getTenant().getOnivTenantId();
        if (onivTenantId != null && owner != null && !owner.equals(onivTenantId)) {
            throw new TenantDatabaseException(409, "TENANT_MISMATCH: tenant " + id + " milik " + owner + ", bukan " + onivTenantId);
        }
        return tenant;
    }

    private ExportStore.Export own(String tenantKey, String exportId) {
        return store.find(exportId).filter(e -> sameTenant(tenantKey, e))
                .orElseThrow(() -> new TenantDatabaseException(404, "ekspor " + exportId + " tidak ada untuk tenant " + tenantKey));
    }

    private static boolean sameTenant(String tenantKey, ExportStore.Export export) {
        return tenantKey.equals(export.getTenantKey());
    }
}
