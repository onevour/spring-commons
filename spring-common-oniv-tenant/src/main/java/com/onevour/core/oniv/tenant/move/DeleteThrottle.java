package com.onevour.core.oniv.tenant.move;

import java.time.Duration;

/**
 * Ukuran dan jeda batch hapus bertahap (purge, bersihkan asal pindah DB). Batch yang lebih lama dari {@link #slow} =
 * ukuran dibagi dua (min. {@link #minBatch}); batch cepat = ukuran naik lagi sampai {@link #maxBatch}. Setelah tiap
 * batch berhenti {@link #pause} supaya WAL / binlog, replika, dan tenant lain di database yang sama sempat bernapas.
 * Satu objek per pekerjaan hapus (tidak thread-safe).
 */
public class DeleteThrottle {

    /** jeda antar batch; diganti di test */
    public interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    public static final int MAX_BATCH = 5_000;
    public static final int MIN_BATCH = 500;
    public static final Duration PAUSE = Duration.ofMillis(100);
    public static final Duration SLOW = Duration.ofSeconds(2);
    /** batas satu statement hapus dan tunggu kunci baris; lewat = batch gagal, dicoba lagi lebih kecil */
    public static final Duration STATEMENT_TIMEOUT = Duration.ofSeconds(30);
    public static final Duration LOCK_TIMEOUT = Duration.ofSeconds(5);

    private final int minBatch;
    private final int maxBatch;
    private final Duration pause;
    private final Duration slow;
    private final Sleeper sleeper;
    private int batch;

    public DeleteThrottle(int minBatch, int maxBatch, Duration pause, Duration slow, Sleeper sleeper) {
        this.minBatch = minBatch;
        this.maxBatch = maxBatch;
        this.pause = pause;
        this.slow = slow;
        this.sleeper = sleeper;
        this.batch = maxBatch;
    }

    public static DeleteThrottle standard() {
        return new DeleteThrottle(MIN_BATCH, MAX_BATCH, PAUSE, SLOW, duration -> Thread.sleep(duration.toMillis()));
    }

    /** ukuran batch berikutnya */
    public int batch() {
        return batch;
    }

    /** catat lama batch terakhir, sesuaikan ukuran, lalu jeda */
    public void after(Duration took) throws InterruptedException {
        if (took.compareTo(slow) > 0) {
            batch = Math.max(minBatch, batch / 2);
        } else if (took.compareTo(slow.dividedBy(4)) < 0) {
            batch = Math.min(maxBatch, batch * 2);
        }
        if (!pause.isZero()) sleeper.sleep(pause);
    }

    /** batch gagal karena batas waktu: perkecil sebelum dicoba lagi; false = sudah minimum, menyerah */
    public boolean shrink() {
        if (batch <= minBatch) return false;
        batch = Math.max(minBatch, batch / 2);
        return true;
    }
}
