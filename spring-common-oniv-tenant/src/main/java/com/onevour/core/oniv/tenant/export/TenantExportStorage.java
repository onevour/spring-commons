package com.onevour.core.oniv.tenant.export;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;

import com.onevour.core.oniv.tenant.archive.TenantArchiveStorage;

/**
 * Tempat file ekspor pelanggan, terpisah dari arsip Oniv (bucket ekspor di prod, enkripsi sisi server bucket; folder
 * lokal {@code onevour.tenant.export.local-dir} di dev / test). Isinya ZIP biasa (tidak dienkripsi library) karena
 * diberikan ke pelanggan.
 */
public interface TenantExportStorage extends TenantArchiveStorage {

    /** ruang kosong tempat ekspor (byte); -1 = tidak diketahui (bucket) */
    default long usableBytes() {
        return -1;
    }

    /** false = tempat ini ditolak (mis. bucket publik); ekspor memakai tempat lain */
    default boolean usable() {
        return true;
    }

    /** ukuran file (byte); -1 = tidak diketahui (unduhan tanpa Content-Length / Range) */
    default long size(String key) throws IOException {
        return -1;
    }

    /** isi file mulai byte ke-{@code offset} (unduhan dilanjutkan, HTTP Range) */
    default InputStream open(String key, long offset) throws IOException {
        InputStream in = open(key);
        long left = offset;
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped <= 0) {
                if (in.read() < 0) break;
                skipped = 1;
            }
            left -= skipped;
        }
        return in;
    }

    /**
     * tautan langsung (presigned) ke file yang berlaku {@code ttl}, dengan nama unduhan {@code filename}; kosong = storage
     * tidak mendukung (folder lokal): file dialirkan lewat aplikasi dan oniv.
     */
    default Optional<URI> presign(String key, Duration ttl, String filename) {
        return Optional.empty();
    }
}
