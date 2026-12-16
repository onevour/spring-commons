package com.onevour.core.oniv.tenant.move;

import com.onevour.core.oniv.tenant.DatabasePlacement;
import com.onevour.core.oniv.tenant.NodeCatalog;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantPools;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.provisioning.TenantDatabaseCreator;
import com.onevour.core.oniv.tenant.provisioning.TenantSchema;
import com.onevour.core.oniv.tenant.provisioning.payload.TenantStatusResult;
import com.onevour.core.registry.model.RegistryMove;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executor;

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
 */
@Slf4j
public class TenantMoveService {

    /** jeda supaya semua instance membaca ulang registry (refresh cache) dan request yang berjalan selesai */
    public static final Duration SETTLE = Duration.ofSeconds(90);

    /** jeda membaca ulang registry selama menunggu oniv mengganti database */
    public static final Duration POLL = Duration.ofSeconds(30);

    /** batas menunggu oniv mengganti database; lewat = dibatalkan, tenant tetap di asal */
    public static final Duration SWITCH_TIMEOUT = Duration.ofMinutes(30);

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

    public TenantMoveService(TenantRouting routing, NodeCatalog catalog, TenantPools pools, TenantDatabaseCreator creator,
                             TenantSchema schema, TenantRows mover, MoveStore store, Executor executor,
                             Sleeper sleeper, Clock clock) {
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
    }

    /** saat start: pindah yang terputus saat menyalin ditandai FAILED, yang sudah menyalin dilanjutkan */
    public void recover() {
        for (MoveRecord record : store.running()) {
            if (record.getStage() == MoveStage.READ_ONLY || record.getStage() == MoveStage.COPYING) {
                log.warn("pindah DB tenant {} terputus saat {}: dibatalkan", record.getTenantKey(), record.getStage());
                executor.execute(() -> abandon(record, "terputus saat " + record.getStage() + " (aplikasi restart)"));
            } else {
                log.info("pindah DB tenant {} dilanjutkan dari {}", record.getTenantKey(), record.getStage());
                executor.execute(() -> finish(record));
            }
        }
    }

    /**
     * Terima permintaan pindah ke database tujuan.
     *
     * @throws TenantDatabaseException 409 bila pindah lain untuk tenant ini sedang berjalan
     */
    public void move(RoutedTenant tenant, Map<String, Object> database) {
        DatabasePlacement target = DatabasePlacement.fromPayload(database, catalog.getEngine());
        if (target.getName() == null) throw new TenantDatabaseException(400, "database.name tujuan wajib diisi");
        DatabasePlacement source = tenant.getPlacement();
        if (source == null) throw new TenantDatabaseException(409, "tenant " + tenant.getTenantKey() + " belum punya database");
        Optional<MoveRecord> running = store.find(tenant.getTenantKey()).filter(r -> r.getStage().isRunning());
        if (running.isPresent()) {
            if (running.get().target().equals(target)) return;
            throw new TenantDatabaseException(409, "pindah DB tenant " + tenant.getTenantKey() + " ke "
                    + running.get().target().poolKey() + " sedang berjalan");
        }
        if (source.equals(target)) {
            log.info("tenant {} sudah di {}", tenant.getTenantKey(), target.poolKey());
            return;
        }
        catalog.learn(target);
        MoveRecord record = MoveRecord.start(tenant.getTenantKey(), source, target, clock.millis());
        store.save(record);
        log.info("pindah DB tenant {}: {} -> {}", tenant.getTenantKey(), source.poolKey(), target.poolKey());
        executor.execute(() -> run(record));
    }

    /**
     * Status untuk oniv: setelah salinan selesai dilaporkan DONE dengan database tujuan, supaya oniv mengganti database
     * di registry. Tanpa catatan pindah = isi registry.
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
            else result.setMoveStatus(RegistryMove.MOVING);
            result.setMoveError(record.getError());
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
            creator.ensure(target);
            DataSource destination = pools.get(target);
            schema.migrate(destination, tenant);
            mover.remove(destination, tenant);
            mover.copy(pools.get(record.source()), destination, tenant);
            stage(record, MoveStage.SWITCHING, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            abandon(record, "dibatalkan");
            return;
        } catch (RuntimeException e) {
            log.error("pindah DB tenant {} gagal saat {}", record.getTenantKey(), record.getStage(), e);
            abandon(record, shorten(e.getMessage()));
            return;
        } finally {
            pools.unpin(target);
            pools.unpin(record.source());
        }
        finish(record);
    }

    /** SWITCHING: tunggu registry di tujuan; CLEANING: hapus data asal */
    void finish(MoveRecord record) {
        pools.pin(record.source());
        try {
            if (record.getStage() == MoveStage.SWITCHING && !awaitSwitch(record)) return;
            settle();
            RoutedTenant tenant = routing.require(record.getTenantKey());
            mover.remove(pools.get(record.source()), tenant);
            stage(record, MoveStage.DONE, null);
            log.info("pindah DB tenant {} selesai: {}", record.getTenantKey(), record.target().poolKey());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            // ** registry sudah di tujuan: tenant tetap dipakai, hanya pembersihan asal yang tertunda (dicoba saat restart)
            log.error("pembersihan asal pindah DB tenant {} gagal", record.getTenantKey(), e);
            record.setError(shorten(e.getMessage()));
            store.save(record);
        } finally {
            pools.unpin(record.source());
        }
    }

    /** true bila registry sudah di tujuan; registry FAILED / batas waktu = dibatalkan */
    private boolean awaitSwitch(MoveRecord record) throws InterruptedException {
        String target = record.target().poolKey();
        long deadline = clock.millis() + SWITCH_TIMEOUT.toMillis();
        while (true) {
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

    /** tenant tetap di asal; salinan di tujuan dihapus */
    private void abandon(MoveRecord record, String error) {
        try {
            routing.find(record.getTenantKey()).ifPresent(tenant -> mover.remove(pools.get(record.target()), tenant));
        } catch (RuntimeException e) {
            log.warn("salinan tenant {} di {} tidak bisa dihapus: {}", record.getTenantKey(), record.target().poolKey(), e.getMessage());
        }
        stage(record, MoveStage.FAILED, error);
        log.warn("pindah DB tenant {} dibatalkan: {}", record.getTenantKey(), error);
    }

    private void stage(MoveRecord record, MoveStage stage, String error) {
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
