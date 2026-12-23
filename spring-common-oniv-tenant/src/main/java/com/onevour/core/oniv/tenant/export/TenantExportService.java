package com.onevour.core.oniv.tenant.export;

import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantContext;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.provisioning.NotSupportedException;
import com.onevour.core.oniv.tenant.provisioning.TenantFile;
import com.onevour.core.oniv.tenant.provisioning.TenantFileStore;
import com.onevour.core.oniv.tenant.provisioning.TenantSeeder;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionExportRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionExportResult;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Ekspor data tenant untuk pelanggan (oniv-account job EXPORT): POST mulai di belakang dan langsung menjawab RUNNING,
 * GET membaca status, GET file mengalirkan ZIP, DELETE menghapusnya. Berlaku untuk tenant aktif, read-only, maupun
 * ditangguhkan (tutup): baris dibaca dengan syarat tenant yang sama dengan purge. Kolom rahasia dari
 * {@link TenantSeeder#exportExcluded()}; aplikasi tanpa hook = 404 NOT_IMPLEMENTED (tidak ada ekspor berisi rahasia).
 */
@Slf4j
public class TenantExportService {

    private static final Pattern EXPORT_ID = Pattern.compile("[A-Za-z0-9-]{8,64}");

    private final TenantRouting routing;

    private final TenantSeeder seeder;

    private final TenantExporter exporter;

    private final ExportStore store;

    private final ExecutorService executor;

    private final TenantFileStore files;

    private final Clock clock;

    private final String runner = UUID.randomUUID().toString();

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

    /** mulai (atau lanjutkan) ekspor; ekspor READY / sedang berjalan = status yang ada (idempoten) */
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
        if (store.claim(exportId, tenant.getTenantKey(), tenant.getTenant().getOnivTenantId(), runner, clock.millis())) {
            executor.submit(() -> run(tenant, exportId, excluded));
            log.info("ekspor tenant {} dimulai ({})", tenant.getTenantKey(), exportId);
        }
        return store.find(exportId).map(ExportStore.Export::result)
                .orElseThrow(() -> new IllegalStateException("ekspor " + exportId + " hilang"));
    }

    public ProvisionExportResult status(String tenantKey, String exportId) {
        return own(tenantKey, exportId).result();
    }

    /** isi ZIP ekspor READY; pemanggil menutup stream */
    public InputStream open(String tenantKey, String exportId) throws IOException {
        ExportStore.Export export = own(tenantKey, exportId);
        if (!ProvisionExportResult.READY.equals(export.getStatus())) {
            throw new TenantDatabaseException(409, "EXPORT_NOT_READY: ekspor " + exportId + " " + export.getStatus());
        }
        return exporter().getStorage().open(export.getStorageKey());
    }

    /** hapus file + catatan ekspor; yang sudah tidak ada = selesai */
    public void delete(String tenantKey, String exportId) throws IOException {
        Optional<ExportStore.Export> export = store.find(exportId).filter(e -> sameTenant(tenantKey, e));
        if (!export.isPresent()) return;
        exporter().getStorage().deleteAll(exporter().key(export.get().getTenantKey(), exportId));
        store.delete(exportId);
        log.info("ekspor tenant {} dihapus ({})", export.get().getTenantKey(), exportId);
    }

    /** hapus semua ekspor tenant (purge: tidak ada salinan data pelanggan setelah purge) */
    public void deleteAll(String tenantKey) throws IOException {
        if (exporter == null) return;
        exporter.getStorage().deleteAll(exporter.prefix(tenantKey));
        store.deleteByTenant(tenantKey);
    }

    private void run(RoutedTenant tenant, String exportId, ExportExclusions excluded) {
        String key = tenant.getTenantKey();
        try {
            DataSource dataSource = routing.dataSource(tenant);
            Consumer<Consumer<TenantFile>> list = files == null ? null : sink -> TenantContext.run(key, () -> seeder.purgeFiles(dataSource, tenant, sink));
            Runnable heartbeat = () -> {
                if (!store.heartbeat(exportId, runner, clock.millis())) throw new IllegalStateException("ekspor " + exportId + " diambil pelari lain");
            };
            TenantExporter.Result result = TenantContext.call(key, () -> exporter.export(dataSource, tenant, exportId, excluded, list, files, heartbeat));
            store.ready(exportId, result.getKey(), result, clock.millis());
        } catch (RuntimeException e) {
            log.warn("ekspor tenant {} gagal ({}): {}", key, exportId, e.getMessage(), e);
            store.failed(exportId, e.getMessage(), clock.millis());
        }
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
