package com.onevour.core.oniv.tenant.provisioning;

import java.io.InputStream;

/**
 * SPI aplikasi: hapus satu file tenant yang dikumpulkan {@link TenantSeeder#purgeFiles} saat purge. Dipanggil worker
 * antrean library (async, bisa diulang), tidak di dalam TenantContext: baris tenant sudah tidak ada.
 * <p>
 * Idempoten: objek yang sudah tidak ada = selesai (kembali normal). Gagal lain = lempar exception; worker mengulang
 * dengan jeda bertambah sampai batas percobaan, lalu FAILED dengan pesan errornya.
 */
public interface TenantFileStore {

    void delete(TenantFile file) throws Exception;

    /**
     * isi file untuk arsip sebelum dihapus (prod, arsip aktif). null = file sudah tidak ada. Tidak di-override = purge
     * dengan arsip gagal untuk file ini (diulang sampai batas percobaan).
     */
    default InputStream open(TenantFile file) throws Exception {
        throw new UnsupportedOperationException("aplikasi belum menyediakan TenantFileStore.open untuk arsip file");
    }

    /** tulis kembali file dari arsip (prosedur pulihkan staff) */
    default void restore(TenantFile file, InputStream content) throws Exception {
        throw new UnsupportedOperationException("aplikasi belum menyediakan TenantFileStore.restore untuk pulihkan arsip");
    }
}
