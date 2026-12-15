package com.onevour.core.registry;

import com.onevour.core.registry.model.RegistryTenant;

/**
 * dipanggil setelah cache menerima tenant baru / berubah dari registry (start tidak dihitung). Contoh: tutup pool
 * lama bila {@code before.getDatabase().samePlacement(after.getDatabase())} false.
 */
public interface TenantChangeListener {

    /**
     * @param before isi cache sebelumnya, null bila tenant baru
     * @param after  isi terbaru dari registry
     */
    void onChange(RegistryTenant before, RegistryTenant after);
}
