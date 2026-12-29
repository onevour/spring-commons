package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.central.OnivManaged;
import com.onevour.core.oniv.tenant.export.ExportExclusions;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionCodesRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionHeadOfficeRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionHeadOfficeResult;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSiteRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSiteResult;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantResult;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionMoveUserRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUpdateUserRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUserRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUserResult;

import javax.sql.DataSource;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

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

    /** modul aktif company = gabungan modul langganan semua site (oniv menyimpannya juga di atribut registry "modules") */
    default void modules(DataSource dataSource, RoutedTenant tenant, Set<String> modules) {
    }

    /** batas paket company = jumlah batas semua site (oniv menyimpannya juga di atribut registry "limits") */
    default void limits(DataSource dataSource, RoutedTenant tenant, Map<String, Object> limits) {
    }

    /**
     * modul aktif satu site (langganan per site), daftar lengkap. {@code siteId} = site_id balikan addSite / seed. oniv
     * juga menyimpannya di atribut site registry "modules"; aplikasi yang tidak menyimpan modul per site cukup membaca
     * atribut itu lewat tenant site.
     */
    default void siteModules(DataSource dataSource, RoutedTenant tenant, String siteId, Set<String> modules) {
    }

    /** batas paket satu site (max_users, max_sites, max_employees; null = tanpa batas), juga di atribut site "limits" */
    default void siteLimits(DataSource dataSource, RoutedTenant tenant, String siteId, Map<String, Object> limits) {
    }

    /** CID / SID dari oniv; balikan site_id aplikasi */
    default String codes(DataSource dataSource, RoutedTenant tenant, ProvisionCodesRequest request) {
        throw new NotSupportedException("codes");
    }

    /** dipanggil setelah status registry berubah ke SUSPENDED / READ_ONLY / ACTIVE (mis. cabut sesi login) */
    default void statusChanged(DataSource dataSource, RoutedTenant tenant, String status) {
    }

    /**
     * File tenant di luar database (lampiran, foto, dokumen di object storage) yang ikut dihapus saat purge. Dipanggil
     * di dalam TenantContext sebelum baris dihapus, selagi data masih utuh; hanya file tenant ini. Library menyimpannya di
     * antrean database utama, lalu worker menghapusnya lewat {@link TenantFileStore} aplikasi secara async (purge tidak
     * menunggu). Ada file tetapi aplikasi tidak menyediakan bean TenantFileStore = purge ditolak sebelum menghapus.
     * <p>
     * File dialirkan ke {@code sink} satu per satu (library menyimpan per 1.000); baca kolom file dengan cursor
     * ({@link com.onevour.core.oniv.tenant.move.TenantCursor}), jangan dikumpulkan di list.
     */
    default void purgeFiles(DataSource dataSource, RoutedTenant tenant, Consumer<TenantFile> sink) {
        for (TenantFile file : purgeFiles(dataSource, tenant)) sink.accept(file);
    }

    /**
     * versi lama {@link #purgeFiles(DataSource, RoutedTenant, Consumer)}: seluruh daftar dimuat ke memori, berisiko OOM
     * untuk tenant dengan jutaan file. Override versi Consumer dan baca baris lewat {@link
     * com.onevour.core.oniv.tenant.move.TenantCursor} (cursor database, bukan list).
     */
    @Deprecated
    default List<TenantFile> purgeFiles(DataSource dataSource, RoutedTenant tenant) {
        return Collections.emptyList();
    }

    /**
     * dipanggil sebelum baris tenant dihapus permanen (purge), database tenant masih utuh. Untuk file object storage
     * pakai {@link #purgeFiles} (antrean async), bukan hook ini: Runnable dijalankan di dalam request purge. Runnable balikan dijalankan setelah semua baris
     * terhapus (dan database khusus tenant dihapus); null = tidak ada. Gagal di sini = purge dibatalkan sebelum ada
     * baris yang terhapus.
     */
    default Runnable beforePurge(DataSource dataSource, RoutedTenant tenant) {
        return null;
    }

    /**
     * dipanggil setelah baris tenant dihapus permanen (purge): bersihkan hal di luar database, mis. file lampiran,
     * cache, push device, job terjadwal. Database tenant mungkin sudah dihapus, jadi jangan membukanya. Aman diulang.
     */
    default void purged(RoutedTenant tenant) {
    }

    default ProvisionSiteResult addSite(DataSource dataSource, RoutedTenant tenant, ProvisionSiteRequest request) {
        throw new NotSupportedException("sites");
    }

    /**
     * UPDATE_SITE dari oniv-account. Bawaan: nama site dan nama perusahaan (company dan site hanya diganti namanya di
     * admin Oniv Account) dirapikan lalu diserahkan ke {@link #renameSite}; tanpa nama tidak ada yang dipanggil.
     * Aplikasi yang juga memakai data lain (mis. zona waktu) menimpa method ini dan tetap memanggil renameSite.
     */
    default void updateSite(DataSource dataSource, RoutedTenant tenant, String siteId, ProvisionSiteRequest request) {
        if (request == null) return;
        String siteName = OnivManaged.name(request.getSiteName(), Integer.MAX_VALUE);
        String companyName = OnivManaged.name(request.getName(), Integer.MAX_VALUE);
        if (siteName == null && companyName == null) return;
        renameSite(dataSource, tenant, siteId, siteName, companyName);
    }

    /**
     * Tulis nama dari oniv ke tabel aplikasi; null = tidak diubah. Aplikasi memotong ke panjang kolomnya
     * ({@link OnivManaged#name}) dan sebaiknya tidak menulis bila nama sama. Bawaan: 404 NOT_IMPLEMENTED
     * (aplikasi yang tidak menyimpan nama company / site), oniv-account melewatinya.
     */
    default void renameSite(DataSource dataSource, RoutedTenant tenant, String siteId, String siteName, String companyName) {
        throw new NotSupportedException("rename site");
    }

    /**
     * Pindah kantor pusat (HO) company produk dari site {@code request.fromSiteId} ke {@code request.toSiteId}. Hanya
     * aplikasi yang memiliki company produk lintas site (ERP, HR). Wajib idempoten dan dua arah: HO sudah di site tujuan
     * = {@link ProvisionHeadOfficeResult#ALREADY_DONE}; batal dikirim dengan from / to ditukar. Dipanggil saat company
     * produk READ_ONLY. Library sudah memastikan from_tenant_id / to_tenant_id cocok dengan registry. Bawaan: 404
     * NOT_IMPLEMENTED (oniv-account menahan pindah HO untuk aplikasi itu).
     */
    default ProvisionHeadOfficeResult headOfficeMoved(DataSource dataSource, RoutedTenant tenant, ProvisionHeadOfficeRequest request) {
        throw new NotSupportedException("head office");
    }

    /**
     * Tabel / kolom rahasia yang tidak boleh ikut ekspor pelanggan (hash kata sandi, token, sesi, kunci API, rahasia
     * MFA). {@link ExportExclusions#none()} bila aplikasi tidak menyimpan rahasia. Bawaan: 404 NOT_IMPLEMENTED, supaya
     * tidak ada ekspor diam-diam berisi rahasia sebelum aplikasi menyebutnya.
     */
    default ExportExclusions exportExcluded() {
        throw new NotSupportedException("export");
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

    /**
     * Akses akun di satu site. Aplikasi yang tenant-nya memuat beberapa site wajib mengganti method ini supaya site lain
     * tidak ikut berubah; [siteId] null = seluruh tenant. Bawaan mengabaikan [siteId], cukup untuk satu tenant per site.
     */
    default void userActive(DataSource dataSource, RoutedTenant tenant, String accountId, String siteId, boolean active) {
        userActive(dataSource, tenant, accountId, active);
    }

    /**
     * MOVE_USER (2.6.0): akun MANAGED pindah site, oniv membuat akun baru. Tautkan user / karyawan / salesman / driver
     * {@code previousAccountId} ke {@code request.accountId} di site baru, pindahkan atau tolak approval tertunda milik
     * user lama. Idempoten terhadap (previousAccountId, accountId). Bawaan: 501, oniv-account menjalankan fallback
     * CREATE_USER (dengan previous_account_id) lalu deactivate akun lama.
     */
    default ProvisionUserResult moveUser(DataSource dataSource, RoutedTenant tenant, String previousAccountId,
                                         ProvisionMoveUserRequest request) {
        throw new NotSupportedException("move user", 501);
    }

    /**
     * UPDATE_USER (2.6.0): admin mengubah external_id / nama akun. {@code request.login} hanya informasi. Bawaan: 501,
     * oniv-account mencatat langkah sebagai unsupported.
     */
    default void updateUser(DataSource dataSource, RoutedTenant tenant, String accountId, ProvisionUpdateUserRequest request) {
        throw new NotSupportedException("update user", 501);
    }
}
