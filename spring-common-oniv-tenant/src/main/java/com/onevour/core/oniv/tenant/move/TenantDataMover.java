package com.onevour.core.oniv.tenant.move;

import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.provisioning.NotSupportedException;

import javax.sql.DataSource;

/**
 * Hook aplikasi: baris mana milik tenant (database SHARED berisi banyak tenant). Tidak di-override = pindah DB tidak
 * didukung (501).
 */
public interface TenantDataMover {

    /** salin semua data tenant dari asal ke tujuan; tujuan sudah dimigrasi dan kosong untuk tenant ini */
    default void copy(DataSource source, DataSource target, RoutedTenant tenant) {
        throw new NotSupportedException("move");
    }

    /** hapus data tenant di satu database (asal setelah pindah, atau salinan tujuan yang gagal) */
    default void remove(DataSource dataSource, RoutedTenant tenant) {
        throw new NotSupportedException("move");
    }
}
