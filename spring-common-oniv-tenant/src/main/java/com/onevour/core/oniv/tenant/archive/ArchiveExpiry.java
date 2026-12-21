package com.onevour.core.oniv.tenant.archive;

import lombok.extern.slf4j.Slf4j;

import java.time.Clock;

/**
 * Hapus arsip tenant yang lewat masa simpan (baku 30 hari): isi storage di bawah prefix arsip dihapus, baris
 * {@value ArchiveStore#TABLE} ditandai EXPIRED. Dijalankan scheduler library tiap jam; gagal = diulang putaran berikut.
 * Lifecycle bucket (35 hari) di prod adalah pengaman kedua bila job ini mati.
 */
@Slf4j
public class ArchiveExpiry implements Runnable {

    private final ArchiveStore store;
    private final TenantArchiveStorage storage;
    private final Clock clock;

    public ArchiveExpiry(ArchiveStore store, TenantArchiveStorage storage, Clock clock) {
        this.store = store;
        this.storage = storage;
        this.clock = clock;
    }

    @Override
    public void run() {
        try {
            for (ArchiveStore.Archive archive : store.expired(clock.millis())) {
                try {
                    storage.deleteAll(archive.getPrefix());
                    store.deleted(archive.getArchiveId(), clock.millis());
                    log.info("arsip tenant {} kedaluwarsa dan dihapus ({})", archive.getTenantKey(), archive.getPrefix());
                } catch (Exception e) {
                    log.warn("arsip {} gagal dihapus, diulang nanti: {}", archive.getArchiveId(), e.getMessage());
                }
            }
        } catch (RuntimeException e) {
            log.warn("daftar arsip kedaluwarsa gagal dibaca: {}", e.getMessage());
        }
    }
}
