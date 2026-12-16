package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionCodesRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSiteRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSiteResult;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantResult;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUserRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUserResult;

import javax.sql.DataSource;
import java.util.Map;
import java.util.Set;

/**
 * Hook aplikasi: isi data bisnis tenant. Satu-satunya tempat kode provisioning yang boleh beda antar aplikasi. Semua
 * method wajib idempoten (oniv-account mengulang job yang gagal). Fitur yang tidak dipakai aplikasi tidak
 * di-override: endpoint-nya menjawab 501.
 */
public interface TenantSeeder {

    /**
     * Kunci tenant bila sudah diketahui sebelum seed (aplikasi per site: company-site). Diisi = library mendaftarkan
     * tenant itu di routing lebih dulu dan menjalankan seed di dalam TenantContext-nya, sehingga JPA aplikasi bisa
     * dipakai. null = kunci baru diketahui dari external_id balikan seed.
     */
    default String tenantKey(ProvisionTenantRequest request) {
        return null;
    }

    /**
     * Aplikasi per site: site baru = tenant baru di database yang sama dengan company-nya. Diisi = library
     * mendaftarkan tenant site itu lalu memanggil {@link #addSite} di dalam TenantContext-nya.
     */
    default String siteTenantKey(RoutedTenant parent, ProvisionSiteRequest request) {
        return null;
    }

    /**
     * Data awal tenant baru (company, site, admin); database dan tabel sudah siap. Semua hook untuk tenant yang sudah
     * dikenal dipanggil di dalam TenantContext tenant itu.
     */
    ProvisionTenantResult seed(DataSource dataSource, RoutedTenant tenant, ProvisionTenantRequest request);

    /** modul aktif; daftar juga disimpan library di atribut registry "modules" */
    default void modules(DataSource dataSource, RoutedTenant tenant, Set<String> modules) {
    }

    /** batas paket; juga disimpan di atribut registry "limits" */
    default void limits(DataSource dataSource, RoutedTenant tenant, Map<String, Object> limits) {
    }

    /** CID / SID dari oniv; balikan site_id aplikasi */
    default String codes(DataSource dataSource, RoutedTenant tenant, ProvisionCodesRequest request) {
        throw new NotSupportedException("codes");
    }

    /** dipanggil setelah status registry berubah ke SUSPENDED / READ_ONLY / ACTIVE (mis. cabut sesi login) */
    default void statusChanged(DataSource dataSource, RoutedTenant tenant, String status) {
    }

    default ProvisionSiteResult addSite(DataSource dataSource, RoutedTenant tenant, ProvisionSiteRequest request) {
        throw new NotSupportedException("sites");
    }

    default void updateSite(DataSource dataSource, RoutedTenant tenant, String siteId, ProvisionSiteRequest request) {
        throw new NotSupportedException("sites");
    }

    default void siteStatus(DataSource dataSource, RoutedTenant tenant, String siteId, String status, String reason) {
        throw new NotSupportedException("sites");
    }

    default ProvisionUserResult createUser(DataSource dataSource, RoutedTenant tenant, ProvisionUserRequest request) {
        throw new NotSupportedException("users");
    }

    default void userActive(DataSource dataSource, RoutedTenant tenant, String accountId, boolean active) {
        throw new NotSupportedException("users");
    }
}
