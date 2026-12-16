package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.RoutedTenant;

import javax.sql.DataSource;

/**
 * Hook aplikasi: buat / perbarui tabel database tenant (Flyway lokasi tenant). Wajib idempoten: dipanggil lagi saat
 * oniv-account mengulang create, dan saat database tujuan pindah DB disiapkan.
 */
public interface TenantSchema {

    void migrate(DataSource dataSource, RoutedTenant tenant);
}
