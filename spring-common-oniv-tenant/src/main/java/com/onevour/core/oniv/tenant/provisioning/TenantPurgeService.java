package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.DatabasePlacement;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantContext;
import com.onevour.core.oniv.tenant.export.TenantExportService;
import com.onevour.core.oniv.tenant.Tier;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantPools;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.archive.ArchiveStore;
import com.onevour.core.oniv.tenant.archive.TenantArchiver;
import com.onevour.core.oniv.tenant.move.DeleteProgress;
import com.onevour.core.oniv.tenant.move.DeleteThrottle;
import com.onevour.core.oniv.tenant.move.TenantRows;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionPurgeRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionPurgeResult;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * Hapus permanen tenant yang dicabut oniv (job PURGE setelah masa tunggu, atau "hapus permanen sekarang"). Sama di
 * semua aplikasi; aplikasi hanya menyebut tabelnya lewat {@code TenantDataMover.tables(.., PURGE)} dan membersihkan hal
 * di luar database lewat {@link TenantSeeder#purged}.
 * <p>
 * Pengaman:
 * <ul>
 * <li>tenant dicari dengan tenant key aplikasi (external_id oniv), bukan ULID oniv: ULID site bisa dipakai tenant lain
 * setelah layanan ditambah lagi, sehingga purge lewat ULID bisa menghapus tenant yang salah. Bentuk ULID ditolak 400;</li>
 * <li>ULID oniv di body harus sama dengan oniv_tenant_id tenant di registry (409 TENANT_MISMATCH);</li>
 * <li>hanya tenant SUSPENDED dengan atribut registry {@code removal.purge_after} yang sudah lewat (409
 * TENANT_NOT_REMOVED): tunggakan tagihan tidak pernah lolos;</li>
 * <li>database hanya dihapus bila tier DEDICATED / ISOLATED dan tidak dipakai tenant lain; database bersama = baris saja.</li>
 * </ul>
 * Aman diulang: tenant yang sudah tidak terdaftar atau databasenya sudah tidak ada = ALREADY_PURGED.
 * <p>
 * 2.5.0, tenant besar: purge adalah job di aplikasi ({@link PurgeStore}). POST pertama mengklaim job dan menjalankannya
 * di thread library; bila selesai dalam {@link #SYNC_WAIT} jawabannya langsung PURGED, bila belum PURGING (HTTP 202) dan
 * oniv membaca status lewat GET. POST lagi selama berjalan tidak membuat job kedua. Baris database bersama dihapus per
 * batch ({@link DeleteThrottle}) dengan progres per tabel, sehingga job yang terputus (restart, instance mati) lanjut dari
 * tabel yang belum selesai. Database khusus tenant langsung di-DROP tanpa menghapus barisnya dulu. Prod: arsip
 * ({@link TenantArchiver}) ditulis dan diverifikasi sebelum baris pertama dihapus; tanpa arsip = 409 ARCHIVE_REQUIRED.
 */
@Slf4j
public class TenantPurgeService {

    public static final String REMOVAL = "removal";
    public static final String PURGE_AFTER = "purge_after";
    /** POST menunggu job selama ini sebelum menjawab PURGING (tenant kecil langsung selesai dalam satu panggilan) */
    public static final Duration SYNC_WAIT = Duration.ofSeconds(20);

    private static final Pattern ULID = Pattern.compile("^[0-9A-HJKMNP-TV-Za-hjkmnp-tv-z]{26}$");

    private final TenantRouting routing;
    private final TenantPools pools;
    private final TenantDatabaseCreator creator;
    private final TenantRows rows;
    private final TenantSeeder seeder;
    private final Clock clock;
    /** antrean hapus file; null = aplikasi tidak punya TenantFileStore (purge dengan file ditolak) */
    private final FilePurgeQueue files;
    /** catatan job; null = purge dijalankan langsung di request (test, aplikasi lama) */
    private final PurgeStore jobs;
    private final ExecutorService executor;
    /** arsip sebelum hapus; null = tanpa arsip */
    private final TenantArchiver archiver;

    /** ekspor pelanggan ikut dihapus saat purge (null = ekspor tidak aktif) */
    private volatile TenantExportService exports;
    /** prod: purge ditolak bila arsip tidak aktif */
    private final boolean archiveRequired;
    private final Duration syncWait;
    private final String instance = UUID.randomUUID().toString();

    public TenantPurgeService(TenantRouting routing, TenantPools pools, TenantDatabaseCreator creator, TenantRows rows,
                              TenantSeeder seeder, Clock clock) {
        this(routing, pools, creator, rows, seeder, clock, null);
    }

    public TenantPurgeService(TenantRouting routing, TenantPools pools, TenantDatabaseCreator creator, TenantRows rows,
                              TenantSeeder seeder, Clock clock, FilePurgeQueue files) {
        this(routing, pools, creator, rows, seeder, clock, files, null, null, null, false, SYNC_WAIT);
    }

    public TenantPurgeService(TenantRouting routing, TenantPools pools, TenantDatabaseCreator creator, TenantRows rows,
                              TenantSeeder seeder, Clock clock, FilePurgeQueue files, PurgeStore jobs, ExecutorService executor,
                              TenantArchiver archiver, boolean archiveRequired, Duration syncWait) {
        this.routing = routing;
        this.pools = pools;
        this.creator = creator;
        this.rows = rows;
        this.seeder = seeder;
        this.clock = clock;
        this.files = files;
        this.jobs = jobs;
        this.executor = executor;
        this.archiver = archiver;
        this.archiveRequired = archiveRequired;
        this.syncWait = syncWait;
        if (jobs != null && executor == null) throw new IllegalArgumentException("job purge butuh executor");
    }

    /**
     * mulai (atau lanjutkan) purge.
     *
     * @return PURGED / ALREADY_PURGED (selesai), atau PURGING (job berjalan, baca lagi lewat {@link #status})
     * @throws TenantDatabaseException 400 key berupa ULID / ULID body kosong, 409 TENANT_MISMATCH / TENANT_NOT_REMOVED /
     *                                 sedang pindah DB / ARCHIVE_REQUIRED, 501 aplikasi belum mendukung PURGE, 503 node
     *                                 tidak bisa dihubungi; job yang gagal dalam waktu tunggu = kode errornya
     */
    public ProvisionPurgeResult purge(String tenantKey, ProvisionPurgeRequest request) {
        long started = clock.millis();
        if (tenantKey == null || ULID.matcher(tenantKey).matches()) {
            throw new TenantDatabaseException(400, "purge wajib memakai tenant key aplikasi (external_id), bukan ULID oniv: " + tenantKey);
        }
        String onivTenantId = request == null ? null : request.getOnivTenantId();
        if (onivTenantId == null || onivTenantId.trim().isEmpty()) {
            throw new TenantDatabaseException(400, "oniv_tenant_id wajib diisi");
        }
        Optional<RoutedTenant> found = routing.evict(tenantKey).filter(t -> tenantKey.equals(t.getTenantKey()));
        if (!found.isPresent()) {
            log.info("purge {}: tenant tidak terdaftar, dianggap sudah dihapus", tenantKey);
            return already(tenantKey, null, started);
        }
        RoutedTenant tenant = found.get();
        requirePurgeable(tenant, onivTenantId.trim());
        if (archiveRequired && archiver == null) {
            throw new TenantDatabaseException(409, "ARCHIVE_REQUIRED: purge di lingkungan ini wajib diarsip dulu, tetapi arsip "
                    + "tenant belum dikonfigurasi (onevour.tenant.archive.*)");
        }
        if (jobs == null) return execute(tenant, request.getReason(), null, null, started);

        PurgeJob job = new PurgeJob();
        job.setTenantKey(tenantKey);
        job.setOnivTenantId(onivTenantId.trim());
        job.setPurgeAfter(String.valueOf(purgeAfter(tenant)));
        job.setReason(request.getReason());
        job.setOwner(instance);
        if (!jobs.claim(job, clock.millis())) {
            // ** job berjalan di instance lain / sudah selesai untuk pencabutan ini: jawab statusnya saja
            return status(tenantKey).orElseThrow(() -> new IllegalStateException("job purge " + tenantKey + " hilang"));
        }
        log.info("purge {} dimulai sebagai job (instance {}), alasan {}", tenantKey, instance, request.getReason());
        Future<?> running = executor.submit(() -> runJob(tenantKey));
        try {
            running.get(syncWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            log.info("purge {} masih berjalan, dijawab PURGING", tenantKey);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException e) {
            log.warn("job purge {} berhenti: {}", tenantKey, e.getCause() == null ? e.getMessage() : e.getCause().getMessage());
        }
        ProvisionPurgeResult result = status(tenantKey).orElseThrow(() -> new IllegalStateException("job purge " + tenantKey + " hilang"));
        if (ProvisionPurgeResult.FAILED.equals(result.getStatus())) {
            PurgeJob failed = jobs.find(tenantKey).orElse(job);
            throw new TenantDatabaseException(failed.getErrorCode() == null ? 500 : failed.getErrorCode(), result.getError());
        }
        return result;
    }

    /** status job purge tenant (GET); kosong = belum pernah dipurge lewat job */
    public Optional<ProvisionPurgeResult> status(String tenantKey) {
        if (jobs == null) return Optional.empty();
        return jobs.find(tenantKey).map(this::result);
    }

    /**
     * ambil ulang job yang pelarinya mati (heartbeat basi), mis. setelah restart. Dipanggil scheduler library tiap menit;
     * aman di banyak instance (klaim bersyarat).
     */
    public void resumeStale() {
        if (jobs == null) return;
        for (PurgeJob stale : jobs.stale(clock.millis())) {
            PurgeJob job = new PurgeJob();
            job.setTenantKey(stale.getTenantKey());
            job.setOnivTenantId(stale.getOnivTenantId());
            job.setPurgeAfter(stale.getPurgeAfter());
            job.setReason(stale.getReason());
            job.setOwner(instance);
            if (jobs.claim(job, clock.millis())) {
                log.warn("purge {} terputus (pelari {} berhenti), dilanjutkan instance {}", stale.getTenantKey(), stale.getOwner(), instance);
                executor.submit(() -> runJob(stale.getTenantKey()));
            }
        }
    }

    /** isi job: dijalankan di thread library, status disimpan di {@link PurgeStore} */
    void runJob(String tenantKey) {
        long started = clock.millis();
        PurgeJob job = jobs.find(tenantKey).orElse(null);
        if (job == null || !instance.equals(job.getOwner())) return;
        try {
            Optional<RoutedTenant> found = routing.evict(tenantKey).filter(t -> tenantKey.equals(t.getTenantKey()));
            if (!found.isPresent()) {
                if (files != null) files.release(tenantKey, job.getArchiveId(), clock.millis());
                jobs.finish(tenantKey, instance, null, clock.millis());
                return;
            }
            RoutedTenant tenant = found.get();
            requirePurgeable(tenant, job.getOnivTenantId());
            ProvisionPurgeResult result = execute(tenant, job.getReason(), job.getArchiveId(), instance, started);
            jobs.finish(tenantKey, instance, result.getMode(), clock.millis());
        } catch (PurgeStore.PurgeTakenOverException e) {
            log.warn(e.getMessage());
        } catch (TenantDatabaseException e) {
            log.error("purge {} gagal ({}): {}", tenantKey, e.getStatus(), e.getMessage());
            jobs.fail(tenantKey, instance, e.getStatus(), e.getMessage(), clock.millis());
        } catch (RuntimeException e) {
            log.error("purge {} gagal", tenantKey, e);
            jobs.fail(tenantKey, instance, 500, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), clock.millis());
        }
    }

    /**
     * urutan purge: file dikumpulkan (WAITING) → arsip (prod) → DROP database khusus tenant, atau hapus baris per batch
     * → file dilepas ke worker → hook aplikasi.
     *
     * @param archiveId arsip READY dari percobaan sebelumnya (dipakai lagi), null = buat baru bila arsip aktif
     * @param owner     pelari job; null = langsung di request (tanpa progres tersimpan)
     */
    private ProvisionPurgeResult execute(RoutedTenant tenant, String reason, String archiveId, String owner, long started) {
        String tenantKey = tenant.getTenantKey();
        DatabasePlacement placement = tenant.getPlacement();
        if (placement == null) return already(tenantKey, null, started);
        boolean own = ownsDatabase(tenant);
        if (own && !creator.exists(placement)) {
            log.info("purge {}: database {} sudah tidak ada", tenantKey, placement.poolKey());
            if (files != null) files.release(tenantKey, archiveId, clock.millis());
            deleteExports(tenantKey);
            seeder.purged(tenant);
            return already(tenantKey, ProvisionPurgeResult.DROP_DATABASE, started);
        }
        Runnable heartbeat = heartbeat(tenantKey, owner);
        DataSource dataSource = routing.dataSource(tenant);

        stage(tenantKey, owner, PurgeJob.STAGE_FILES);
        FileSink sink = new FileSink(tenantKey, files, clock.millis(), heartbeat);
        TenantContext.run(tenantKey, () -> seeder.purgeFiles(dataSource, tenant, sink));
        int queued = sink.finish();
        if (owner != null && queued > 0) jobs.filesQueued(tenantKey, queued);
        Runnable afterRows = TenantContext.call(tenantKey, () -> seeder.beforePurge(dataSource, tenant));

        String archive = archiveId;
        if (archiver != null && !ready(archive)) {
            stage(tenantKey, owner, PurgeJob.STAGE_ARCHIVING);
            archive = TenantContext.call(tenantKey, () -> archiver.archive(dataSource, tenant, heartbeat)).getArchiveId();
            if (owner != null) jobs.archived(tenantKey, archive);
        }

        Map<String, Long> deleted;
        String mode;
        if (own) {
            // ** database hanya milik tenant ini: DROP langsung, tanpa menghapus baris satu per satu (60 GB = detik, bukan jam)
            stage(tenantKey, owner, PurgeJob.STAGE_DROPPING);
            pools.close(placement.poolKey());
            creator.drop(placement);
            deleted = java.util.Collections.emptyMap();
            mode = ProvisionPurgeResult.DROP_DATABASE;
        } else {
            stage(tenantKey, owner, PurgeJob.STAGE_DELETING);
            DeleteProgress progress = owner == null ? DeleteProgress.NONE : jobs.progress(tenantKey, owner, clock::millis);
            deleted = rows.purge(dataSource, tenant, progress, DeleteThrottle.standard());
            mode = ProvisionPurgeResult.DELETE_ROWS;
        }
        // ** file baru boleh dihapus worker setelah baris tenant pasti terhapus
        if (files != null) files.release(tenantKey, archive, clock.millis());
        if (afterRows != null) afterRows.run();
        deleteExports(tenantKey);
        seeder.purged(tenant);
        ProvisionPurgeResult result = result(tenantKey, ProvisionPurgeResult.PURGED, mode,
                owner == null ? deleted : jobs.tables(tenantKey), started);
        result.setFilesQueued(queued);
        result.setFilesPending(pending(tenantKey));
        result.setArchiveId(archive);
        log.info("tenant {} dihapus permanen ({}): {} baris, {} file masuk antrean hapus, arsip {}, alasan {}", tenantKey, mode,
                result.getRows(), queued, archive, reason);
        return result;
    }

    public void setExports(TenantExportService exports) {
        this.exports = exports;
    }

    /** tidak ada salinan data pelanggan setelah purge selain arsip Oniv; gagal = purge FAILED dan diulang */
    private void deleteExports(String tenantKey) {
        if (exports == null) return;
        try {
            exports.deleteAll(tenantKey);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("ekspor tenant " + tenantKey + " gagal dihapus: " + e.getMessage(), e);
        }
    }

    private boolean ready(String archiveId) {
        if (archiveId == null) return false;
        return archiver.getStore().find(archiveId).map(a -> ArchiveStore.READY.equals(a.getStatus())).orElse(false);
    }

    private Runnable heartbeat(String tenantKey, String owner) {
        if (owner == null) return () -> {
        };
        return () -> {
            if (!jobs.heartbeat(tenantKey, owner, clock.millis())) throw new PurgeStore.PurgeTakenOverException(tenantKey);
        };
    }

    private void stage(String tenantKey, String owner, String stage) {
        if (owner == null) return;
        if (!jobs.stage(tenantKey, owner, stage, clock.millis())) throw new PurgeStore.PurgeTakenOverException(tenantKey);
    }

    // ** diulang setelah purge yang terputus sesudah baris terhapus: file WAITING tetap dilepas ke worker
    private ProvisionPurgeResult already(String tenantKey, String mode, long started) {
        String archiveId = jobs == null ? null : jobs.find(tenantKey).map(PurgeJob::getArchiveId).orElse(null);
        if (files != null) files.release(tenantKey, archiveId, clock.millis());
        ProvisionPurgeResult result = result(tenantKey, ProvisionPurgeResult.ALREADY_PURGED, mode, null, started);
        result.setFilesPending(pending(tenantKey));
        result.setArchiveId(archiveId);
        return result;
    }

    private long pending(String tenantKey) {
        return files == null ? 0 : files.pending(tenantKey);
    }

    private ProvisionPurgeResult result(PurgeJob job) {
        String status = PurgeJob.PURGED.equals(job.getStatus()) ? ProvisionPurgeResult.PURGED
                : PurgeJob.FAILED.equals(job.getStatus()) ? ProvisionPurgeResult.FAILED : ProvisionPurgeResult.PURGING;
        long end = job.getFinishedAt() == null ? clock.millis() : job.getFinishedAt();
        ProvisionPurgeResult result = result(job.getTenantKey(), status, job.getMode(), jobs.tables(job.getTenantKey()), job.getStartedAt());
        result.setDurationMs(Math.max(0, end - job.getStartedAt()));
        result.setStage(job.getStage());
        result.setFilesQueued(job.getFilesQueued());
        result.setFilesPending(pending(job.getTenantKey()));
        result.setError(job.getError());
        result.setStartedAt(job.getStartedAt());
        result.setFinishedAt(job.getFinishedAt());
        result.setArchiveId(job.getArchiveId());
        if (job.getArchiveId() != null && archiver != null) {
            archiver.getStore().find(job.getArchiveId())
                    .ifPresent(a -> result.setArchiveExpiresAt(Instant.ofEpochMilli(a.getExpiresAt()).toString()));
        }
        return result;
    }

    private void requirePurgeable(RoutedTenant tenant, String onivTenantId) {
        String key = tenant.getTenantKey();
        if (!onivTenantId.equals(tenant.getTenant().getOnivTenantId())) {
            throw new TenantDatabaseException(409, "TENANT_MISMATCH: tenant " + key + " milik oniv "
                    + tenant.getTenant().getOnivTenantId() + ", bukan " + onivTenantId);
        }
        if (tenant.isMoving()) {
            throw new TenantDatabaseException(409, "tenant " + key + " sedang maintenance (pindah database), ulangi setelah selesai");
        }
        if (!TenantProvisioningService.SUSPENDED.equalsIgnoreCase(tenant.getTenant().getStatus())) {
            throw new TenantDatabaseException(409, "TENANT_NOT_REMOVED: tenant " + key + " berstatus " + tenant.getTenant().getStatus());
        }
        LocalDate purgeAfter = purgeAfter(tenant);
        // ** tanggal hapus dihitung oniv di zona site; toleransi satu hari untuk beda zona dengan UTC
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC)).plusDays(1);
        if (purgeAfter == null || purgeAfter.isAfter(today)) {
            throw new TenantDatabaseException(409, "TENANT_NOT_REMOVED: tenant " + key + " tidak sedang dicabut atau tanggal hapusnya ("
                    + purgeAfter + ") belum lewat");
        }
    }

    private static LocalDate purgeAfter(RoutedTenant tenant) {
        Object removal = tenant.getTenant().getAttributes() == null ? null : tenant.getTenant().getAttributes().get(REMOVAL);
        if (!(removal instanceof Map)) return null;
        Object value = ((Map<?, ?>) removal).get(PURGE_AFTER);
        if (value == null) return null;
        try {
            return LocalDate.parse(value.toString());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** database tier DEDICATED / ISOLATED yang hanya dipakai tenant ini (dan tenant site-nya) */
    private boolean ownsDatabase(RoutedTenant tenant) {
        return ownsDatabase(routing, tenant);
    }

    /** database tier DEDICATED / ISOLATED yang hanya dipakai tenant ini (dan tenant site-nya) */
    static boolean ownsDatabase(TenantRouting routing, RoutedTenant tenant) {
        if (tenant.getPlacement().getTier() == Tier.SHARED) return false;
        String key = tenant.getTenantKey();
        for (RoutedTenant other : routing.sameDatabase(tenant)) {
            String otherKey = other.getTenantKey();
            if (!otherKey.equals(key) && !otherKey.startsWith(key + "-")) return false;
        }
        return true;
    }

    private ProvisionPurgeResult result(String tenantKey, String status, String mode, Map<String, Long> tables,
                                               long started) {
        ProvisionPurgeResult result = new ProvisionPurgeResult();
        result.setTenantKey(tenantKey);
        result.setStatus(status);
        result.setMode(mode);
        long total = 0;
        if (tables != null) {
            result.getTables().putAll(tables);
            for (long count : tables.values()) total += count;
        }
        result.setRows(total);
        result.setDurationMs(Math.max(0, clock.millis() - started));
        return result;
    }
}
