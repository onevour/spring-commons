package com.onevour.core.oniv.tenant;

import com.onevour.core.registry.RegistryClient;
import com.onevour.core.registry.TenantCache;
import com.onevour.core.registry.model.RegistrySite;
import com.onevour.core.registry.model.RegistryTenant;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Peta tenant -> database, satu-satunya sumber: reg_tenant registry (lewat {@link TenantCache}). Tidak ada tabel peta
 * tenant di database aplikasi. Pool dibuka saat tenant pertama dipakai dan ditutup bila database lamanya tidak dipakai
 * lagi (setelah pindah DB).
 */
@Slf4j
public class TenantRouting {

    private final TenantCache cache;

    private final RegistryClient client;

    private final NodeCatalog catalog;

    private final TenantPools pools;

    private final SiteTenants sites;

    public TenantRouting(TenantCache cache, RegistryClient client, NodeCatalog catalog, TenantPools pools) {
        this.cache = cache;
        this.client = client;
        this.catalog = catalog;
        this.pools = pools;
        this.sites = new SiteTenants(client);
        cache.addListener(this::onChange);
    }

    /**
     * tenant dari cache (tidak ada = registry ditanya sekali). Kunci "TENANT-SITE" yang bukan tenant registry dicari
     * sebagai site registry milik tenant "TENANT" (aplikasi dengan satu tenant per company dan banyak site, mis. DRC):
     * database milik company, status yang paling ketat dari company dan site.
     */
    public Optional<RoutedTenant> find(String tenantKey) {
        if (tenantKey == null || tenantKey.trim().isEmpty()) return Optional.empty();
        Optional<RegistryTenant> tenant = cache.find(tenantKey);
        if (tenant.isPresent()) return tenant.map(this::route);
        return siteTenant(tenantKey).map(this::route);
    }

    /**
     * Semua site satu tenant sebagai tenant "TENANT-SITE" (site utama dulu), untuk job per site aplikasi dengan banyak
     * site per tenant.
     */
    public List<RoutedTenant> sites(RoutedTenant tenant) {
        RegistryTenant parent = tenant.getTenant();
        List<RoutedTenant> result = new ArrayList<>();
        if (parent.getSiteId() != null) {
            result.add(route(SiteTenants.of(parent, mainSite(parent), parent.getTenantKey() + "-" + parent.getSiteId())));
        }
        for (RegistrySite site : sites.of(parent.getTenantKey())) {
            if (site.getSiteId() == null || site.getSiteId().equalsIgnoreCase(parent.getSiteId())) continue;
            result.add(route(SiteTenants.of(parent, site, parent.getTenantKey() + "-" + site.getSiteId())));
        }
        return result;
    }

    private static RegistrySite mainSite(RegistryTenant parent) {
        RegistrySite main = new RegistrySite();
        main.setSiteId(parent.getSiteId());
        main.setStatus(parent.getStatus());
        return main;
    }

    private Optional<RegistryTenant> siteTenant(String key) {
        int dash = key.indexOf('-');
        if (dash <= 0 || dash == key.length() - 1) return Optional.empty();
        Optional<RegistryTenant> parent = cache.find(key.substring(0, dash));
        if (!parent.isPresent()) return Optional.empty();
        String siteId = key.substring(dash + 1);
        // ** site utama = site_id tenant itu sendiri (registry tidak selalu mendaftarkannya sebagai site)
        if (siteId.equalsIgnoreCase(parent.get().getSiteId())) {
            return Optional.of(SiteTenants.of(parent.get(), mainSite(parent.get()), key));
        }
        for (RegistrySite site : sites.of(parent.get().getTenantKey())) {
            if (siteId.equalsIgnoreCase(site.getSiteId())) return Optional.of(SiteTenants.of(parent.get(), site, key));
        }
        return Optional.empty();
    }

    /** semua tenant registry aplikasi ini yang sudah punya database (startup: migrasi, sesi, job per tenant) */
    public List<RoutedTenant> all() {
        List<RoutedTenant> result = new ArrayList<>();
        for (RegistryTenant tenant : cache.all()) {
            try {
                RoutedTenant routed = route(tenant);
                if (routed.getPlacement() != null) result.add(routed);
            } catch (TenantDatabaseException e) {
                log.warn("tenant {} dilewati: {}", tenant.getTenantKey(), e.getMessage());
            }
        }
        return result;
    }

    /**
     * Tenant yang boleh dikerjakan job berkala dan listener: punya database, ACTIVE / READ_ONLY, dan tidak sedang
     * dipindah (job ditahan sampai pindah selesai).
     */
    public List<String> usableKeys() {
        List<String> keys = new ArrayList<>();
        for (RoutedTenant tenant : all()) {
            if (tenant.isUsable() && !tenant.isMoving()) keys.add(tenant.getTenantKey());
        }
        return keys;
    }

    public Optional<RoutedTenant> findByOnivTenantId(String onivTenantId) {
        return cache.findByOnivTenantId(onivTenantId).map(this::route);
    }

    public Optional<RoutedTenant> findByLoginCode(String loginCode) {
        return cache.findByLoginCode(loginCode).map(this::route);
    }

    /** @throws TenantDatabaseException 404 bila tenant tidak terdaftar */
    public RoutedTenant require(String tenantKey) {
        return find(tenantKey).orElseThrow(() -> new TenantDatabaseException(404, "tenant " + tenantKey + " tidak terdaftar"));
    }

    /**
     * Pool database tenant untuk request biasa; tenant READ_ONLY / sedang pindah tetap dilayani, penulisan dicegah lewat
     * {@link RoutedTenant#isReadOnly()}.
     *
     * @throws TenantDatabaseException 404 tidak terdaftar, 409 belum punya database, 423 tenant ditangguhkan
     */
    public DataSource dataSource(String tenantKey) {
        RoutedTenant tenant = require(tenantKey);
        if (!tenant.isUsable()) {
            throw new TenantDatabaseException(423, "tenant " + tenantKey + " " + tenant.getTenant().getStatus());
        }
        return dataSource(tenant);
    }

    /** pool database tenant apa pun statusnya (provisioning, pindah DB) */
    public DataSource dataSource(RoutedTenant tenant) {
        if (tenant.getPlacement() == null) {
            throw new TenantDatabaseException(409, "tenant " + tenant.getTenantKey() + " belum punya database");
        }
        return pools.get(tenant.getPlacement());
    }

    /**
     * Baca ulang satu tenant dari registry sekarang, tanpa menunggu refresh berkala. Dipanggil oniv-account setelah
     * pindah DB / ubah status (endpoint evict) dan oleh service provisioning setelah menulis ke registry.
     */
    public Optional<RoutedTenant> evict(String tenantKey) {
        sites.evict(tenantKey);
        int dash = tenantKey.indexOf('-');
        if (dash > 0) sites.evict(tenantKey.substring(0, dash));
        Optional<RegistryTenant> fresh = client.tenant(tenantKey);
        if (!fresh.isPresent()) {
            Optional<RoutedTenant> site = find(tenantKey);
            if (site.isPresent()) return site;
        }
        fresh.ifPresent(cache::put);
        log.info("tenant {} dibaca ulang dari registry: {}", tenantKey, fresh.isPresent() ? "ada" : "tidak ada");
        return fresh.map(this::route);
    }

    /** tulis hasil dari registry ke cache (setelah PUT tenant / status / move) */
    public RoutedTenant put(RegistryTenant tenant) {
        cache.put(tenant);
        return route(tenant);
    }

    private RoutedTenant route(RegistryTenant tenant) {
        DatabasePlacement placement = DatabasePlacement.fromRegistry(tenant.getDatabase(), catalog.getEngine());
        if (placement != null) catalog.learn(placement);
        return new RoutedTenant(tenant, placement);
    }

    /** database tenant berubah (pindah DB selesai): pool lama ditutup bila tidak dipakai tenant lain */
    void onChange(RegistryTenant before, RegistryTenant after) {
        if (before == null || Objects.equals(poolKey(before), poolKey(after))) return;
        log.info("database tenant {} berubah: {} -> {}", after.getTenantKey(), poolKey(before), poolKey(after));
        List<String> used = new ArrayList<>();
        for (RegistryTenant tenant : cache.all()) {
            String key = poolKey(tenant);
            if (key != null) used.add(key);
        }
        pools.retain(used);
    }

    private String poolKey(RegistryTenant tenant) {
        try {
            DatabasePlacement placement = DatabasePlacement.fromRegistry(tenant.getDatabase(), catalog.getEngine());
            return placement == null ? null : placement.poolKey();
        } catch (TenantDatabaseException e) {
            return null;
        }
    }
}
