package com.onevour.core.oniv.tenant.move;

import com.onevour.core.oniv.tenant.DatabasePlacement;
import com.onevour.core.oniv.tenant.MoveTlsException;
import com.onevour.core.oniv.tenant.NodeCatalog;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantPools;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.provisioning.NotSupportedException;
import com.onevour.core.oniv.tenant.provisioning.TenantDatabaseCreator;
import com.onevour.core.oniv.tenant.provisioning.TenantSchema;
import com.onevour.core.oniv.tenant.provisioning.payload.TenantStatusResult;
import com.onevour.core.registry.model.RegistryMove;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Pindah DB satu tenant, sama di semua aplikasi. oniv-account mencatat MOVING di registry lalu memanggil POST move;
 * permintaan dijawab segera, pekerjaan berjalan di latar, satu pindah pada satu waktu:
 * <ol>
 * <li>READ_ONLY: tenant hanya baca (registry MOVING); tunggu instance lain melihatnya.</li>
 * <li>COPYING: database tujuan dibuat, dimigrasi, data disalin per batch ({@link TenantRows}, tabel dari
 * {@link TenantDataMover}).</li>
 * <li>SWITCHING: GET status menjawab DONE dengan database tujuan; tunggu oniv mengganti database di registry.</li>
 * <li>CLEANING: registry sudah di tujuan; tunggu instance lain, data di asal dihapus.</li>
 * </ol>
 * Gagal sebelum registry diganti = tenant tetap di asal dan salinan di tujuan dihapus. Setelah restart READ_ONLY /
 * COPYING ditandai FAILED; SWITCHING / CLEANING dilanjutkan.
 * <p>
 * Pindah online (2.6.0, body {@code online: true}), tenant tidak maintenance selama salin:
 * <ol>
 * <li>SYNCING: registry belum MOVING. Tujuan dibuat dan dimigrasi, penangkap perubahan ({@link ChangeCapture},
 * trigger) dipasang sebelum salin keyset ({@link TenantRows#copyOnline}, bisa dilanjutkan), lalu perubahan dikejar
 * berulang. GET status = SYNCING, lalu READY bila salin selesai dan sisa perubahan di bawah
 * {@link MoveLimits#getReadyPending()}. Tidak READY dalam {@link MoveLimits#getCatchUpLimit()} = FAILED.</li>
 * <li>CUTOVER: oniv mencatat MOVING lalu memanggil POST move/cutover. Tunggu semua instance melihat maintenance, kejar
 * sisa perubahan sampai 0, salin tabel tanpa penangkap, cocokkan jumlah baris, naikkan sequence, lepas penangkap.
 * Lebih lama dari {@link MoveLimits#getCutoverLimit()} = FAILED, tenant tetap di asal.</li>
 * <li>SWITCHING / CLEANING seperti pindah biasa.</li>
 * </ol>
 * Restart: SYNCING lanjut dari progres per tabel (trigger yang hilang dipasang lagi, tabelnya disalin ulang), CUTOVER
 * diulang. Gagal sebelum SWITCHING = penangkap dilepas, salinan di tujuan dihapus, FAILED; tenant tetap di asal.
 * Aplikasi tidak boleh deploy migrasi skema selama tenant {@link #isSyncing}.
 * <p>
 * Pindah wajib TLS (2.6.1, body {@code tls_required: true}, pindah lintas data center): semua koneksi pindah ke asal dan
 * tujuan (salin, penangkap, Flyway tujuan, provisioner CREATE DATABASE, hapus) memakai pool / URL TLS terverifikasi
 * terpisah ({@link TenantPools#getVerified}). Sebelum apa pun dibuat, asal dan tujuan dicoba lewat TLS; gagal =
 * {@link MoveTlsException} 422 tanpa catatan pindah. Gagal TLS di tengah pindah = FAILED dengan kode yang sama di
 * {@code move_error}. Tidak pernah turun ke plaintext. Tanpa tls_required = koneksi persis seperti 2.6.0.
 * <p>
 * Banyak instance: setiap pekerjaan pindah dijalankan satu pemilik ({@link MoveStore#claim}, seperti purge). Pemilik
 * mengirim heartbeat tiap {@link MoveLimits#getOwnerHeartbeat()}; heartbeat lebih tua dari
 * {@link MoveLimits#getOwnerStale()} = pemilik mati, pindah diambil alih instance lain (saat start atau cek berkala).
 * Instance yang kehilangan klaim berhenti tanpa mengubah tahap. GET status dan POST cutover bisa di instance mana saja
 * (dibaca / ditulis di store).
 */
@Slf4j
public class TenantMoveService {

    /** jeda supaya semua instance membaca ulang registry (refresh cache) dan request yang berjalan selesai */
    public static final Duration SETTLE = Duration.ofSeconds(90);

    /** jeda membaca ulang registry selama menunggu oniv mengganti database */
    public static final Duration POLL = Duration.ofSeconds(30);

    /** batas menunggu oniv mengganti database; lewat = dibatalkan, tenant tetap di asal */
    public static final Duration SWITCH_TIMEOUT = Duration.ofMinutes(30);

    /** status GET pindah online: tenant ACTIVE, salin / kejar perubahan berjalan */
    public static final String SYNCING = "SYNCING";

    /** status GET pindah online: siap cutover (oniv mencatat MOVING lalu POST move/cutover) */
    public static final String READY = "READY";

    /** catatan pindah online FAILED selama ini dibersihkan lagi saat start (sisa trigger) */
    static final Duration CLEANUP_WINDOW = Duration.ofDays(7);

    /** cara menunggu; tes menggantinya */
    public interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    private final TenantRouting routing;
    private final NodeCatalog catalog;
    private final TenantPools pools;
    private final TenantDatabaseCreator creator;
    private final TenantSchema schema;
    private final TenantRows mover;
    private final MoveStore store;
    private final Executor executor;
    private final Sleeper sleeper;
    private final Clock clock;
    private final ChangeCapture capture;
    private final MoveLimits limits;

    /** pemilik pekerjaan pindah di store: satu per instance aplikasi */
    private final String instance = UUID.randomUUID().toString();

    /** pekerjaan yang dijalankan instance ini; false = klaim hilang (diambil instance lain), berhenti di cek berikut */
    private final Map<String, Boolean> owned = new ConcurrentHashMap<>();

    /** pekerjaan yang menunggu di executor */
    private final Set<String> queued = ConcurrentHashMap.newKeySet();

    private volatile ScheduledExecutorService ticker;

    /** klaim pindah hilang: instance lain sudah mengambil alih, instance ini berhenti tanpa mengubah tahap */
    static final class OwnershipLost extends RuntimeException {
        OwnershipLost(String tenantKey) {
            super("pindah DB tenant " + tenantKey + " diambil alih instance lain");
        }
    }

    public TenantMoveService(TenantRouting routing, NodeCatalog catalog, TenantPools pools, TenantDatabaseCreator creator,
                             TenantSchema schema, TenantRows mover, MoveStore store, Executor executor,
                             Sleeper sleeper, Clock clock) {
        this(routing, catalog, pools, creator, schema, mover, store, executor, sleeper, clock, ChangeCapture.NONE, new MoveLimits());
    }

    /** @param capture penangkap perubahan pindah online; {@link ChangeCapture#NONE} = pindah online 404 NOT_IMPLEMENTED */
    public TenantMoveService(TenantRouting routing, NodeCatalog catalog, TenantPools pools, TenantDatabaseCreator creator,
                             TenantSchema schema, TenantRows mover, MoveStore store, Executor executor,
                             Sleeper sleeper, Clock clock, ChangeCapture capture, MoveLimits limits) {
        this.routing = routing;
        this.catalog = catalog;
        this.pools = pools;
        this.creator = creator;
        this.schema = schema;
        this.mover = mover;
        this.store = store;
        this.executor = executor;
        this.sleeper = sleeper;
        this.clock = clock;
        this.capture = Objects.requireNonNull(capture, "capture");
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    /**
     * saat start: pindah biasa yang terputus saat menyalin ditandai FAILED, pindah online (SYNCING / CUTOVER) dan yang
     * sudah menyalin dilanjutkan; sisa penangkap pindah online yang gagal dilepas
     */
    public void recover() {
        for (MoveRecord record : store.failedOnline(clock.millis() - CLEANUP_WINDOW.toMillis())) {
            dispatch(record.getTenantKey(), r -> r.isOnline() && r.getStage() == MoveStage.FAILED, this::release);
        }
        for (MoveRecord record : store.running()) {
            dispatch(record.getTenantKey(), r -> r.getStage().isRunning(), this::resume);
        }
        startTicker();
    }

    /** lanjutkan pindah yang terputus sesuai tahapnya (instance ini sudah pemiliknya) */
    private void resume(MoveRecord record) {
        if (record.getStage() == MoveStage.READ_ONLY || record.getStage() == MoveStage.COPYING) {
            log.warn("pindah DB tenant {} terputus saat {}: dibatalkan", record.getTenantKey(), record.getStage());
            abandon(record, "terputus saat " + record.getStage() + " (aplikasi restart)");
        } else if (record.getStage() == MoveStage.SYNCING || record.getStage() == MoveStage.CUTOVER) {
            log.info("pindah DB online tenant {} dilanjutkan dari {} (instance {})", record.getTenantKey(), record.getStage(), instance);
            runOnline(record);
        } else {
            log.info("pindah DB tenant {} dilanjutkan dari {} (instance {})", record.getTenantKey(), record.getStage(), instance);
            finish(record);
        }
    }

    /**
     * jalankan pekerjaan pindah di executor sebagai pemilik tunggal: klaim di store saat mulai, catatan dibaca ulang
     * (bisa sudah selesai di instance lain), klaim dilepas setelah selesai. Klaim gagal = pindah dijalankan instance
     * lain yang masih hidup: dilewati.
     */
    private void dispatch(String key, Predicate<MoveRecord> still, Consumer<MoveRecord> task) {
        if (!queued.add(key)) return;
        executor.execute(() -> {
            queued.remove(key);
            if (owned.containsKey(key)) return;
            long now = clock.millis();
            if (!store.claim(key, instance, now, now - limits.getOwnerStale().toMillis())) {
                log.info("pindah DB tenant {} dijalankan instance lain: dilewati", key);
                return;
            }
            owned.put(key, Boolean.TRUE);
            try {
                store.find(key).filter(still).ifPresent(task);
            } catch (OwnershipLost e) {
                log.warn("{}: instance {} berhenti", e.getMessage(), instance);
            } finally {
                owned.remove(key);
                store.unclaim(key, instance);
            }
        });
    }

    /**
     * heartbeat pekerjaan milik instance ini, lalu ambil alih pindah yang pemiliknya mati (bila instance ini sedang
     * tidak menjalankan pindah lain). Dipanggil berkala.
     */
    void tick() {
        long now = clock.millis();
        for (Map.Entry<String, Boolean> each : owned.entrySet()) {
            if (each.getValue() && !store.heartbeat(each.getKey(), instance, now)) {
                each.setValue(Boolean.FALSE);
                log.warn("klaim pindah DB tenant {} hilang (instance {}): berhenti di cek berikut", each.getKey(), instance);
            }
        }
        if (!store.claims() || !owned.isEmpty() || !queued.isEmpty()) return;
        for (MoveRecord record : store.running()) {
            String key = record.getTenantKey();
            // ** klaim dulu: hanya pemilik mati (heartbeat basi) atau tanpa pemilik yang diambil
            if (store.claim(key, instance, now, now - limits.getOwnerStale().toMillis())) {
                log.warn("pindah DB tenant {} tanpa pemilik hidup: diambil alih instance {}", key, instance);
                dispatch(key, r -> r.getStage().isRunning(), this::resume);
                return;
            }
        }
    }

    private void startTicker() {
        if (ticker != null) return;
        synchronized (this) {
            if (ticker != null) return;
            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "tenant-move-heartbeat");
                thread.setDaemon(true);
                return thread;
            });
            long period = Math.max(1, limits.getOwnerHeartbeat().toMillis());
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    tick();
                } catch (RuntimeException e) {
                    log.warn("heartbeat pindah DB gagal: {}", e.getMessage());
                }
            }, period, period, TimeUnit.MILLISECONDS);
            ticker = scheduler;
        }
    }

    /** hentikan heartbeat (aplikasi berhenti); pekerjaan pindah diambil alih instance lain setelah klaim basi */
    public void shutdown() {
        ScheduledExecutorService scheduler = ticker;
        if (scheduler != null) scheduler.shutdownNow();
    }

    /** klaim hilang = berhenti (instance lain sudah menjalankan pindah ini) */
    private void checkOwner(String key) {
        if (Boolean.FALSE.equals(owned.get(key))) throw new OwnershipLost(key);
    }

    /**
     * true = tenant sedang pindah online (SYNCING / CUTOVER): trigger penangkap terpasang di database asal. Aplikasi
     * menahan migrasi skema / job besar tenant ini selama true.
     */
    public boolean isSyncing(String tenantKey) {
        return store.find(tenantKey)
                .map(r -> r.isOnline() && (r.getStage() == MoveStage.SYNCING || r.getStage() == MoveStage.CUTOVER))
                .orElse(false);
    }

    /**
     * Terima permintaan pindah ke database tujuan.
     *
     * @throws TenantDatabaseException 409 bila pindah lain untuk tenant ini sedang berjalan
     */
    public void move(RoutedTenant tenant, Map<String, Object> database) {
        move(tenant, database, false);
    }

    /**
     * Terima permintaan pindah; {@code online} = tenant tetap ACTIVE selama salin, cutover diminta lewat
     * {@link #cutover}.
     *
     * @throws TenantDatabaseException 409 bila pindah lain untuk tenant ini sedang berjalan; 404 NOT_IMPLEMENTED bila
     *                                 online tanpa {@link ChangeCapture}
     */
    public void move(RoutedTenant tenant, Map<String, Object> database, boolean online) {
        move(tenant, database, online, false);
    }

    /**
     * Terima permintaan pindah; {@code tlsRequired} = semua koneksi pindah wajib TLS terverifikasi (2.6.1).
     *
     * @throws MoveTlsException 422 MOVE_TLS_REQUIRED / MOVE_TLS_FAILED bila asal atau tujuan tidak bisa dihubungi lewat
     *                          TLS terverifikasi; tidak ada catatan pindah, trigger, maupun salinan yang dibuat
     */
    public void move(RoutedTenant tenant, Map<String, Object> database, boolean online, boolean tlsRequired) {
        if (online && !capture.isSupported()) throw new NotSupportedException("online move");
        DatabasePlacement target = DatabasePlacement.fromPayload(database, catalog.getEngine());
        if (target.getName() == null) throw new TenantDatabaseException(400, "database.name tujuan wajib diisi");
        DatabasePlacement source = tenant.getPlacement();
        if (source == null) throw new TenantDatabaseException(409, "tenant " + tenant.getTenantKey() + " belum punya database");
        Optional<MoveRecord> running = store.find(tenant.getTenantKey()).filter(r -> r.getStage().isRunning());
        if (running.isPresent()) {
            if (running.get().target().equals(target)) {
                if (tlsRequired && !running.get().isTlsRequired()) {
                    throw new TenantDatabaseException(409, "pindah DB tenant " + tenant.getTenantKey() + " ke " + target.poolKey()
                            + " sedang berjalan tanpa TLS; pindah wajib TLS (tls_required) tidak bisa menumpang, batalkan dulu");
                }
                return;
            }
            throw new TenantDatabaseException(409, "pindah DB tenant " + tenant.getTenantKey() + " ke "
                    + running.get().target().poolKey() + " sedang berjalan");
        }
        if (source.equals(target)) {
            log.info("tenant {} sudah di {}", tenant.getTenantKey(), target.poolKey());
            return;
        }
        catalog.learn(target);
        if (tlsRequired) verifyTls(tenant.getTenantKey(), source, target);
        if (online) {
            // ** cek awal sebelum trigger / salinan apa pun: salin utuh saat cutover harus kecil
            FullCopyEstimate estimate = FullCopyEstimate.of(mover.fullCopies(tlsRequired ? pools.getVerified(source) : pools.get(source),
                    tenant, capture::captures, null), limits);
            if (!estimate.isSuitable()) {
                log.warn("pindah DB online tenant {} ditolak: {}", tenant.getTenantKey(), estimate.message());
                if (tlsRequired) pools.closeVerified(source);
                throw new OnlineMoveNotSuitableException(estimate);
            }
            MoveRecord record = MoveRecord.startOnline(tenant.getTenantKey(), source, target, clock.millis());
            record.setTlsRequired(tlsRequired);
            apply(record, estimate);
            store.clearTables(tenant.getTenantKey());
            store.save(record);
            claimNew(tenant.getTenantKey());
            log.info("pindah DB online tenant {}: {} -> {}", tenant.getTenantKey(), source.poolKey(), target.poolKey());
            dispatch(tenant.getTenantKey(), r -> r.getStage() == MoveStage.SYNCING, this::runOnline);
            return;
        }
        MoveRecord record = MoveRecord.start(tenant.getTenantKey(), source, target, clock.millis());
        record.setTlsRequired(tlsRequired);
        store.save(record);
        claimNew(tenant.getTenantKey());
        log.info("pindah DB tenant {}: {} -> {}", tenant.getTenantKey(), source.poolKey(), target.poolKey());
        dispatch(tenant.getTenantKey(), r -> r.getStage() == MoveStage.READ_ONLY, this::run);
    }

    /**
     * cek awal pindah wajib TLS: satu koneksi TLS terverifikasi ke database asal (user runtime) dan ke server tujuan
     * (user provisioner; database tujuan belum tentu ada). Gagal = pool TLS ditutup, tanpa catatan pindah.
     */
    private void verifyTls(String key, DatabasePlacement source, DatabasePlacement target) {
        try {
            try (java.sql.Connection ignored = pools.getVerified(source).getConnection()) {
                log.info("pindah DB tenant {}: TLS terverifikasi ke asal {} berhasil", key, source.poolKey());
            } catch (java.sql.SQLException | RuntimeException e) {
                Optional<MoveTlsException> tls = MoveTlsException.classify(e, "asal " + source.poolKey());
                if (tls.isPresent()) throw tls.get();
                throw new TenantDatabaseException(503, "database asal " + source.poolKey() + " tidak bisa dihubungi lewat TLS: "
                        + e.getMessage(), e);
            }
            creator.exists(target, true);
            log.info("pindah DB tenant {}: TLS terverifikasi ke tujuan {} berhasil", key, target.poolKey());
        } catch (RuntimeException e) {
            pools.closeVerified(source);
            log.warn("pindah DB tenant {} wajib TLS ditolak: {}", key, e.getMessage());
            throw e;
        }
    }

    /** pool database asal pindah: TLS terverifikasi bila tls_required, selain itu pool biasa seperti 2.6.0 */
    private DataSource sourcePool(MoveRecord record) {
        return record.isTlsRequired() ? pools.getVerified(record.source()) : pools.get(record.source());
    }

    private DataSource targetPool(MoveRecord record) {
        return record.isTlsRequired() ? pools.getVerified(record.target()) : pools.get(record.target());
    }

    /** pesan gagal pindah; pindah wajib TLS = kode MOVE_TLS_* bila penyebabnya TLS */
    private static String failure(MoveRecord record, RuntimeException e) {
        if (record.isTlsRequired()) {
            Optional<MoveTlsException> tls = MoveTlsException.classify(e, record.source().poolKey() + " / " + record.target().poolKey());
            if (tls.isPresent()) return tls.get().getMessage();
        }
        return e.getMessage();
    }

    /** buat database tujuan; tls_required = koneksi provisioner TLS terverifikasi, selain itu seperti 2.6.0 */
    private void ensureTarget(MoveRecord record) {
        if (record.isTlsRequired()) creator.ensure(record.target(), true);
        else creator.ensure(record.target());
    }

    private void closeTls(MoveRecord record) {
        if (!record.isTlsRequired()) return;
        pools.closeVerified(record.source());
        pools.closeVerified(record.target());
    }

    /** pindah baru: tidak ada pindah berjalan, jadi sisa klaim lama (pindah selesai) diambil paksa */
    private void claimNew(String key) {
        store.claim(key, instance, clock.millis(), Long.MAX_VALUE);
        startTicker();
    }

    /**
     * POST move/cutover: oniv sudah mencatat MOVING di registry (tenant maintenance). Hanya untuk pindah online yang
     * READY; diulang setelah cutover berjalan = diterima tanpa perubahan.
     *
     * @throws TenantDatabaseException 404 tanpa pindah DB, 409 bukan online / belum READY / registry belum MOVING / gagal
     */
    public void cutover(RoutedTenant tenant) {
        String key = tenant.getTenantKey();
        MoveRecord record = store.find(key).orElseThrow(() -> new TenantDatabaseException(404, "tidak ada pindah DB tenant " + key));
        if (!record.isOnline()) throw new TenantDatabaseException(409, "pindah DB tenant " + key + " bukan pindah online");
        MoveStage stage = record.getStage();
        if (stage == MoveStage.FAILED) throw new TenantDatabaseException(409, "pindah DB tenant " + key + " gagal: " + record.getError());
        if (stage != MoveStage.SYNCING) return;
        if (!ready(record)) {
            throw new TenantDatabaseException(409, "pindah DB tenant " + key + " belum READY (salin selesai: " + record.isSynced()
                    + ", sisa perubahan " + record.getPendingChanges() + ")");
        }
        RoutedTenant fresh = routing.evict(key).orElse(tenant);
        if (!fresh.isMoving()) throw new TenantDatabaseException(409, "registry tenant " + key + " belum MOVING");
        if (!store.transition(key, MoveStage.SYNCING, MoveStage.CUTOVER, clock.millis())) {
            MoveStage now = store.find(key).map(MoveRecord::getStage).orElse(MoveStage.FAILED);
            if (now != MoveStage.CUTOVER) throw new TenantDatabaseException(409, "pindah DB tenant " + key + " sudah " + now);
        }
        log.info("cutover pindah DB tenant {} diminta", key);
    }

    /**
     * Status untuk oniv: setelah salinan selesai dilaporkan DONE dengan database tujuan, supaya oniv mengganti database
     * di registry. Pindah online: SYNCING / READY selama salin, MOVING saat cutover. Tanpa catatan pindah = isi registry.
     */
    public Optional<TenantStatusResult> status(String tenantKey) {
        return store.find(tenantKey).map(record -> {
            MoveStage stage = record.getStage();
            boolean copied = stage == MoveStage.SWITCHING || stage == MoveStage.CLEANING || stage == MoveStage.DONE;
            DatabasePlacement shown = copied ? record.target() : record.source();
            TenantStatusResult result = new TenantStatusResult();
            result.setTenantKey(tenantKey);
            result.setDbKey(shown.getSentKey());
            result.setDatabaseName(shown.getName());
            if (copied) result.setMoveStatus(RegistryMove.DONE);
            else if (stage == MoveStage.FAILED) result.setMoveStatus(RegistryMove.FAILED);
            else if (stage == MoveStage.SYNCING) result.setMoveStatus(ready(record) ? READY : SYNCING);
            else result.setMoveStatus(RegistryMove.MOVING);
            result.setMoveError(record.getError());
            if (record.isOnline()) {
                TenantStatusResult.MoveProgress progress = new TenantStatusResult.MoveProgress();
                progress.setStage(stage.name());
                progress.setRowsCopied(record.getRowsCopied());
                progress.setTablesDone(record.getTablesDone());
                progress.setTablesTotal(record.getTablesTotal());
                progress.setSynced(record.isSynced());
                progress.setPendingChanges(record.getPendingChanges());
                progress.setRound(record.getRounds());
                progress.setStartedAt(record.getStartedAt());
                progress.setFullCopyTables(record.getFullCopyTables());
                progress.setFullCopyRows(record.getFullCopyRows());
                progress.setCutoverEstimateSeconds(record.getCutoverEstimateSeconds());
                result.setMoveProgress(progress);
            }
            return result;
        });
    }

    void run(MoveRecord record) {
        DatabasePlacement target = record.target();
        pools.pin(target);
        pools.pin(record.source());
        try {
            settle();
            stage(record, MoveStage.COPYING, null);
            RoutedTenant tenant = routing.require(record.getTenantKey());
            ensureTarget(record);
            DataSource destination = targetPool(record);
            schema.migrate(destination, tenant);
            mover.remove(destination, tenant);
            mover.copy(sourcePool(record), destination, tenant);
            stage(record, MoveStage.SWITCHING, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            abandon(record, "dibatalkan");
            return;
        } catch (OwnershipLost e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("pindah DB tenant {} gagal saat {}", record.getTenantKey(), record.getStage(), e);
            abandon(record, shorten(failure(record, e)));
            return;
        } finally {
            pools.unpin(target);
            pools.unpin(record.source());
        }
        finish(record);
    }

    // ---------------------------------------------------------------- pindah online

    private boolean ready(MoveRecord record) {
        return record.isSynced() && record.getPendingChanges() < limits.getReadyPending();
    }

    /** pindah online: SYNCING (salin keyset, kejar perubahan, tunggu cutover) lalu CUTOVER; dilanjutkan setelah restart */
    void runOnline(MoveRecord record) {
        DatabasePlacement target = record.target();
        String key = record.getTenantKey();
        pools.pin(target);
        pools.pin(record.source());
        try {
            RoutedTenant tenant = routing.require(key);
            DataSource from = sourcePool(record);
            ensureTarget(record);
            DataSource to = targetPool(record);
            if (record.getStage() == MoveStage.SYNCING) {
                schema.migrate(to, tenant);
                // ** progres kosong = pindah baru: sisa salinan lama di tujuan dibuang dulu
                if (store.tables(key).isEmpty()) mover.remove(to, tenant);
                if (!sync(record, tenant, from, to)) return;
                record.setStage(MoveStage.CUTOVER);
                // ** saat cutover dicatat di store oleh instance yang menerima POST cutover
                record.setCutoverAt(store.find(key).map(MoveRecord::getCutoverAt).filter(at -> at > 0).orElse(clock.millis()));
            }
            cutover(record, tenant, from, to);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            abandon(record, "dibatalkan");
            return;
        } catch (OwnershipLost e) {
            throw e;
        } catch (RuntimeException e) {
            log.error("pindah DB online tenant {} gagal saat {}", key, record.getStage(), e);
            abandon(record, shorten(failure(record, e)));
            return;
        } finally {
            pools.unpin(target);
            pools.unpin(record.source());
        }
        finish(record);
    }

    /**
     * Salin dan kejar perubahan sampai cutover diminta (tahap di store berganti CUTOVER, bisa dari instance lain).
     * Tiap {@link MoveLimits#getRecheck()}: penangkap dipastikan terpasang (tabel yang dibuat ulang disalin lagi dari
     * awal) dan tabel baru di daftar {@link TenantDataMover} ikut dipasang penangkap lalu disalin.
     *
     * @return false = pindah dibatalkan / gagal
     */
    private boolean sync(MoveRecord record, RoutedTenant tenant, DataSource from, DataSource to) throws InterruptedException {
        String key = record.getTenantKey();
        CopyProgress progress = progress(record);
        long syncedAt = record.isSynced() ? clock.millis() : 0;
        long readyAt = 0;
        // ** -1 = belum pernah: penangkap wajib dipasang sebelum salin pertama
        long checkedAt = -1;
        long warnedAt = -1;
        long fullCheckedAt = -1;
        long roundsAtSync = record.getRounds();
        while (true) {
            checkOwner(key);
            MoveStage stage = store.find(key).map(MoveRecord::getStage).orElse(MoveStage.FAILED);
            if (stage == MoveStage.CUTOVER) return true;
            if (stage != MoveStage.SYNCING) {
                log.warn("pindah DB online tenant {} berhenti: tahap {}", key, stage);
                return false;
            }
            long now = clock.millis();
            if (checkedAt < 0 || now - checkedAt >= limits.getRecheck().toMillis()) {
                checkedAt = now;
                if (ensureCapture(record, tenant, from, to, progress)) {
                    record.setSynced(false);
                    readyAt = 0;
                }
            }
            if (!record.isSynced()) {
                mover.copyOnline(from, to, tenant, progress, capture::captures);
                capture.copied(from, to, tenant);
                record.setSynced(true);
                syncedAt = clock.millis();
                roundsAtSync = record.getRounds();
                log.info("pindah DB online tenant {}: salin keyset selesai, {} baris", key, record.getRowsCopied());
            }
            long applied = capture.catchUp(from, to, tenant, applier(key, tenant, from, to));
            long pending = capture.pending(from, to, tenant);
            record.setPendingChanges(pending);
            record.setRounds(record.getRounds() + 1);
            record.setUpdatedAt(clock.millis());
            now = clock.millis();
            // ** saat READY (dan tiap recheck selama READY): ukuran tabel salin utuh bisa sudah tumbuh
            if (ready(record) && (readyAt == 0 || fullCheckedAt < 0 || now - fullCheckedAt >= limits.getRecheck().toMillis())) {
                fullCheckedAt = now;
                FullCopyEstimate estimate = fullCopy(key, tenant, from);
                apply(record, estimate);
                if (!estimate.isSuitable()) {
                    abandon(record, estimate.message());
                    return false;
                }
            }
            store.progress(record);
            if (pending > limits.getPendingWarn() && (warnedAt < 0 || now - warnedAt >= Duration.ofMinutes(10).toMillis())) {
                warnedAt = now;
                log.warn("pindah DB online tenant {}: {} perubahan menunggu di log (batas peringatan {})", key, pending,
                        limits.getPendingWarn());
            }
            if (ready(record)) {
                if (readyAt == 0) {
                    readyAt = now;
                    log.info("pindah DB online tenant {} READY: sisa {} perubahan", key, pending);
                }
                if (now - readyAt >= limits.getCutoverWait().toMillis()) {
                    abandon(record, "cutover tidak diminta dalam " + limits.getCutoverWait().toHours() + " jam");
                    return false;
                }
            } else if (readyAt == 0) {
                boolean late = now - syncedAt >= limits.getCatchUpLimit().toMillis();
                boolean tooMany = limits.getMaxRounds() > 0 && record.getRounds() - roundsAtSync >= limits.getMaxRounds();
                if (late || tooMany) {
                    abandon(record, "perubahan tidak terkejar: sisa " + pending + " perubahan setelah "
                            + (record.getRounds() - roundsAtSync) + " putaran");
                    return false;
                }
            }
            if (applied == 0) sleeper.sleep(limits.getSyncPoll());
        }
    }

    /**
     * pasang penangkap untuk semua tabel yang dikejar (dan tabel baru) sebelum disalin; tabel yang penangkapnya baru
     * dipasang padahal sudah mulai disalin = disalin ulang dari awal (perubahan selama penangkap hilang tidak tercatat)
     *
     * @return true = ada yang harus disalin lagi
     */
    private boolean ensureCapture(MoveRecord record, RoutedTenant tenant, DataSource from, DataSource to, CopyProgress progress) {
        Map<String, MoveTableProgress> plan = new LinkedHashMap<>();
        for (MoveTableProgress each : progress.tables()) plan.put(each.getTableName(), each);
        List<TenantTable> watched = new ArrayList<>();
        boolean fresh = false;
        for (TenantTable table : mover.copyTables(from, tenant)) {
            MoveTableProgress known = plan.get(table.getName());
            if (known == null) {
                fresh = true;
                if (capture.captures(table)) watched.add(table);
            } else if (known.getMode() == MoveTableProgress.Mode.KEYSET) {
                watched.add(table);
            }
        }
        if (fresh && !plan.isEmpty()) log.warn("pindah DB online tenant {}: tabel baru di tengah pindah, ikut disalin", record.getTenantKey());
        Set<String> installed = capture.start(from, to, tenant, watched);
        boolean again = fresh;
        for (String name : installed) {
            MoveTableProgress known = plan.get(name);
            if (known == null || (known.getLastPk() == null && known.getRowsCopied() == 0 && !known.isDone())) continue;
            log.warn("penangkap perubahan tabel {} tenant {} hilang (tabel dibuat ulang?): tabel disalin ulang dari awal", name,
                    record.getTenantKey());
            known.setLastPk(null);
            known.setRowsCopied(0);
            known.setDone(false);
            progress.save(known);
            again = true;
        }
        return again;
    }

    /** perkiraan salin utuh untuk tabel FULL yang belum selesai di rencana yang berjalan */
    private FullCopyEstimate fullCopy(String key, RoutedTenant tenant, DataSource from) {
        Set<String> full = new HashSet<>();
        for (MoveTableProgress table : store.tables(key)) {
            if (table.getMode() == MoveTableProgress.Mode.FULL && !table.isDone()) full.add(table.getTableName());
        }
        return FullCopyEstimate.of(full.isEmpty() ? java.util.Collections.emptyList()
                : mover.fullCopies(from, tenant, capture::captures, full), limits);
    }

    private static void apply(MoveRecord record, FullCopyEstimate estimate) {
        record.setFullCopyTables(estimate.getTables().size());
        record.setFullCopyRows(estimate.getRows());
        record.setCutoverEstimateSeconds(estimate.getSeconds());
    }

    /** CUTOVER: registry MOVING; tunggu semua instance, kejar sampai 0, tabel tanpa penangkap, cocokkan, sequence */
    private void cutover(MoveRecord record, RoutedTenant tenant, DataSource from, DataSource to) throws InterruptedException {
        String key = record.getTenantKey();
        long deadline = (record.getCutoverAt() == 0 ? clock.millis() : record.getCutoverAt()) + limits.getCutoverLimit().toMillis();
        settle();
        TenantRows.CutoverGuard guard = new TenantRows.CutoverGuard() {
            @Override
            public void checkpoint() {
                checkOwner(key);
                if (clock.millis() > deadline) {
                    throw new IllegalStateException("cutover melewati batas maintenance " + limits.getCutoverLimit().getSeconds()
                            + " detik: dibatalkan, tenant tetap di asal");
                }
            }

            @Override
            public boolean allowFull(String table, long rows) {
                return rows <= limits.getFullCopyMaxRows();
            }
        };
        guard.checkpoint();
        // ** tabel baru sejak putaran terakhir: tanpa penangkap, jadi disalin utuh di bawah maintenance
        CopyProgress progress = progress(record);
        mover.copyOnline(from, to, tenant, progress, table -> false);
        long left = Math.max(1, deadline - clock.millis());
        if (!capture.awaitCaughtUp(from, to, tenant, applier(key, tenant, from, to), Duration.ofMillis(left))) {
            throw new IllegalStateException("perubahan tenant " + key + " belum habis dalam batas cutover");
        }
        guard.checkpoint();
        mover.cutover(from, to, tenant, progress, guard);
        guard.checkpoint();
        capture.stop(from, to, tenant);
        record.setPendingChanges(0);
        stage(record, MoveStage.SWITCHING, null);
        log.info("cutover pindah DB tenant {} selesai, menunggu oniv mengganti database", key);
    }

    /** salin ulang perubahan; hanya tabel keyset (tabel FULL disalin utuh saat cutover, SKIPPED tidak disalin) */
    private ChangeCapture.Applier applier(String key, RoutedTenant tenant, DataSource from, DataSource to) {
        Set<String> keyset = new HashSet<>();
        for (MoveTableProgress table : store.tables(key)) {
            if (table.getMode() == MoveTableProgress.Mode.KEYSET) keyset.add(table.getTableName());
        }
        return changes -> {
            checkOwner(key);
            Map<String, List<List<Object>>> wanted = new LinkedHashMap<>();
            for (Map.Entry<String, List<List<Object>>> e : changes.entrySet()) {
                if (keyset.contains(e.getKey())) wanted.put(e.getKey(), e.getValue());
            }
            return mover.recopy(from, to, tenant, wanted);
        };
    }

    /** progres per tabel di store; angka ringkas di catatan pindah ikut diperbarui untuk GET status */
    private CopyProgress progress(MoveRecord record) {
        String key = record.getTenantKey();
        return new CopyProgress() {
            @Override
            public List<MoveTableProgress> tables() {
                return store.tables(key);
            }

            @Override
            public void save(MoveTableProgress progress) {
                checkOwner(key);
                store.saveTable(key, progress);
                long rows = 0;
                int done = 0;
                List<MoveTableProgress> all = store.tables(key);
                for (MoveTableProgress each : all) {
                    rows += each.getRowsCopied();
                    if (each.isDone()) done++;
                }
                record.setRowsCopied(rows);
                record.setTablesDone(done);
                record.setTablesTotal(all.size());
                record.setUpdatedAt(clock.millis());
                store.progress(record);
            }
        };
    }

    /** lepas penangkap pindah online yang sudah gagal (sisa trigger / log setelah restart) */
    private void release(MoveRecord record) {
        try {
            routing.find(record.getTenantKey()).ifPresent(tenant -> {
                capture.stop(sourcePool(record), targetPool(record), tenant);
                log.info("sisa penangkap pindah DB tenant {} di {} dibersihkan", record.getTenantKey(), record.source().poolKey());
            });
        } catch (RuntimeException e) {
            log.error("sisa penangkap pindah DB tenant {} di {} tidak bisa dibersihkan: {}", record.getTenantKey(),
                    record.source().poolKey(), e.getMessage());
        }
    }

    // ---------------------------------------------------------------- selesai / batal

    /** SWITCHING: tunggu registry di tujuan; CLEANING: hapus data asal */
    void finish(MoveRecord record) {
        pools.pin(record.source());
        try {
            if (record.getStage() == MoveStage.SWITCHING && !awaitSwitch(record)) return;
            settle();
            RoutedTenant tenant = routing.require(record.getTenantKey());
            mover.remove(sourcePool(record), tenant);
            stage(record, MoveStage.DONE, null);
            if (record.isOnline()) store.clearTables(record.getTenantKey());
            log.info("pindah DB tenant {} selesai: {}", record.getTenantKey(), record.target().poolKey());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (OwnershipLost e) {
            throw e;
        } catch (RuntimeException e) {
            // ** registry sudah di tujuan: tenant tetap dipakai, hanya pembersihan asal yang tertunda (dicoba saat restart)
            log.error("pembersihan asal pindah DB tenant {} gagal", record.getTenantKey(), e);
            record.setError(shorten(failure(record, e)));
            store.save(record);
        } finally {
            pools.unpin(record.source());
            closeTls(record);
        }
    }

    /** true bila registry sudah di tujuan; registry FAILED / batas waktu = dibatalkan */
    private boolean awaitSwitch(MoveRecord record) throws InterruptedException {
        String target = record.target().poolKey();
        long deadline = clock.millis() + SWITCH_TIMEOUT.toMillis();
        while (true) {
            checkOwner(record.getTenantKey());
            Optional<RoutedTenant> fresh = routing.evict(record.getTenantKey());
            if (fresh.isEmpty()) {
                abandon(record, "tenant tidak ada di registry");
                return false;
            }
            DatabasePlacement current = fresh.get().getPlacement();
            if (current != null && target.equals(current.poolKey())) {
                stage(record, MoveStage.CLEANING, null);
                return true;
            }
            RegistryMove move = fresh.get().getTenant().getMove();
            if (move != null && RegistryMove.FAILED.equalsIgnoreCase(move.getStatus())) {
                abandon(record, "dibatalkan oniv-account: " + move.getError());
                return false;
            }
            if (clock.millis() >= deadline) {
                abandon(record, "oniv-account tidak mengganti database dalam " + SWITCH_TIMEOUT.toMinutes() + " menit");
                return false;
            }
            sleeper.sleep(POLL);
        }
    }

    /** tenant tetap di asal; penangkap dilepas (pindah online), salinan di tujuan dihapus */
    private void abandon(MoveRecord record, String error) {
        checkOwner(record.getTenantKey());
        if (record.isOnline()) release(record);
        try {
            routing.find(record.getTenantKey()).ifPresent(tenant -> mover.remove(targetPool(record), tenant));
        } catch (RuntimeException e) {
            log.warn("salinan tenant {} di {} tidak bisa dihapus: {}", record.getTenantKey(), record.target().poolKey(), e.getMessage());
        }
        if (record.isOnline()) store.clearTables(record.getTenantKey());
        stage(record, MoveStage.FAILED, error);
        closeTls(record);
        log.warn("pindah DB tenant {} dibatalkan: {}", record.getTenantKey(), error);
    }

    private void stage(MoveRecord record, MoveStage stage, String error) {
        checkOwner(record.getTenantKey());
        record.setStage(stage);
        record.setError(error);
        record.setUpdatedAt(clock.millis());
        store.save(record);
    }

    private void settle() throws InterruptedException {
        sleeper.sleep(SETTLE);
    }

    private static String shorten(String message) {
        String text = Objects.toString(message, "gagal");
        return text.length() > 480 ? text.substring(0, 480) : text;
    }
}
