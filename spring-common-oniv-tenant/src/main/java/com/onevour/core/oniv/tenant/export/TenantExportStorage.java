package com.onevour.core.oniv.tenant.export;

import com.onevour.core.oniv.tenant.archive.TenantArchiveStorage;

/**
 * Tempat file ekspor pelanggan, terpisah dari arsip Oniv (bucket ekspor di prod, enkripsi sisi server bucket; folder
 * lokal {@code onevour.tenant.export.local-dir} di dev / test). Isinya ZIP biasa (tidak dienkripsi library) karena
 * diberikan ke pelanggan.
 */
public interface TenantExportStorage extends TenantArchiveStorage {
}
