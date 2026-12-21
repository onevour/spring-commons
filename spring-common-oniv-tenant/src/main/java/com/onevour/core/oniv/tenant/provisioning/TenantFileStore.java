package com.onevour.core.oniv.tenant.provisioning;

/**
 * SPI aplikasi: hapus satu file tenant yang dikumpulkan {@link TenantSeeder#purgeFiles} saat purge. Dipanggil worker
 * antrean library (async, bisa diulang), tidak di dalam TenantContext: baris tenant sudah tidak ada.
 * <p>
 * Idempoten: objek yang sudah tidak ada = selesai (kembali normal). Gagal lain = lempar exception; worker mengulang
 * dengan jeda bertambah sampai batas percobaan, lalu FAILED dengan pesan errornya.
 */
public interface TenantFileStore {

    void delete(TenantFile file) throws Exception;
}
