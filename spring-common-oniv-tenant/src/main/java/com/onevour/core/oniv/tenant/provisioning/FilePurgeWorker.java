package com.onevour.core.oniv.tenant.provisioning;

import lombok.extern.slf4j.Slf4j;

import com.onevour.core.oniv.tenant.archive.TenantArchiver;

import java.io.InputStream;
import java.io.OutputStream;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Worker antrean {@link FilePurgeQueue}: menghapus file tenant yang sudah dipurge lewat {@link TenantFileStore}
 * aplikasi, per batch. Gagal = diulang dengan jeda 30 dtk x 2^(percobaan-1), maksimal 1 jam; setelah
 * {@value #MAX_ATTEMPTS} percobaan FAILED dengan pesan error terakhir (tidak diulang lagi, terlihat di log / tabel).
 * Aman di banyak instance: klaim memakai FOR UPDATE SKIP LOCKED.
 */
@Slf4j
public class FilePurgeWorker implements Runnable {

    public static final int MAX_ATTEMPTS = 10;
    public static final int BATCH = 100;
    /** batch per putaran, supaya satu putaran tidak berjalan terlalu lama */
    static final int MAX_BATCHES = 20;
    static final Duration FIRST_DELAY = Duration.ofSeconds(30);
    static final Duration MAX_DELAY = Duration.ofHours(1);
    /** RUNNING lebih lama dari ini = instance mati di tengah, diklaim ulang */
    static final Duration STALE = Duration.ofMinutes(10);

    private final FilePurgeQueue queue;
    private final TenantFileStore store;
    private final Clock clock;
    /** null = arsip tidak aktif; file dengan archive_id lalu gagal (diulang) sampai arsip dikonfigurasi */
    private final TenantArchiver archiver;
    private Map<String, Long> lastCounts;

    public FilePurgeWorker(FilePurgeQueue queue, TenantFileStore store, Clock clock) {
        this(queue, store, clock, null);
    }

    public FilePurgeWorker(FilePurgeQueue queue, TenantFileStore store, Clock clock, TenantArchiver archiver) {
        this.queue = queue;
        this.store = store;
        this.clock = clock;
        this.archiver = archiver;
    }

    /** satu putaran; dipanggil scheduler library. Error antrean (database utama mati) hanya dicatat, putaran berikut mengulang */
    @Override
    public void run() {
        try {
            int deleted = drain();
            report(deleted);
        } catch (RuntimeException e) {
            log.warn("antrean hapus file tenant gagal dibaca: {}", e.getMessage());
        }
    }

    /** @return jumlah file yang selesai dihapus putaran ini */
    int drain() {
        queue.reclaim(clock.millis() - STALE.toMillis(), clock.millis());
        int deleted = 0;
        for (int batch = 0; batch < MAX_BATCHES; batch++) {
            List<FilePurgeQueue.Claimed> claimed = queue.claim(BATCH, clock.millis());
            if (claimed.isEmpty()) break;
            for (FilePurgeQueue.Claimed item : claimed) {
                if (delete(item)) deleted++;
            }
        }
        return deleted;
    }

    private boolean delete(FilePurgeQueue.Claimed item) {
        int attempts = item.attempts + 1;
        try {
            if (item.archiveId != null) archive(item);
            store.delete(item.file);
            queue.done(item.id, attempts, clock.millis());
            return true;
        } catch (Exception e) {
            String error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (attempts >= MAX_ATTEMPTS) {
                queue.failed(item.id, attempts, error, clock.millis());
                log.error("file tenant {} {} gagal dihapus setelah {} percobaan: {}", item.tenantKey, item.file, attempts, error);
            } else {
                queue.retry(item.id, attempts, error, clock.millis() + backoff(attempts).toMillis(), clock.millis());
                log.warn("file tenant {} {} gagal dihapus (percobaan {}), diulang: {}", item.tenantKey, item.file, attempts, error);
            }
            return false;
        }
    }

    // ** file disalin terenkripsi ke arsip sebelum dihapus; file asal yang sudah tidak ada = tidak ada yang diarsip
    private void archive(FilePurgeQueue.Claimed item) throws Exception {
        if (archiver == null) throw new IllegalStateException("file harus diarsip (" + item.archiveId + ") tetapi arsip tidak aktif");
        try (InputStream in = store.open(item.file)) {
            if (in == null) return;
            try (OutputStream out = archiver.fileOutput(item.archiveId, item.file)) {
                byte[] buffer = new byte[64 * 1024];
                int n;
                while ((n = in.read(buffer)) >= 0) out.write(buffer, 0, n);
            }
        }
        archiver.fileArchived(item.archiveId);
    }

    /** jeda sebelum percobaan berikutnya setelah {@code attempts} kali gagal */
    static Duration backoff(int attempts) {
        long seconds = FIRST_DELAY.getSeconds() << Math.min(attempts - 1, 20);
        return seconds >= MAX_DELAY.getSeconds() ? MAX_DELAY : Duration.ofSeconds(seconds);
    }

    // ** log hanya bila ada yang dikerjakan atau jumlah per status berubah, supaya tidak membanjiri log
    private void report(int deleted) {
        Map<String, Long> counts = queue.counts();
        counts.remove(FilePurgeQueue.DONE);
        if (deleted > 0 || !counts.equals(lastCounts)) {
            log.info("hapus file tenant: {} selesai putaran ini, antrean {}", deleted, counts);
        }
        lastCounts = counts;
    }
}
