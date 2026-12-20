package com.onevour.core.oniv.tenant;

import com.onevour.core.registry.RegistryClient;
import com.onevour.core.registry.model.RegistrySite;
import com.onevour.core.registry.model.RegistryTenant;
import lombok.extern.slf4j.Slf4j;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Site registry per tenant (GET .../tenants/{key}/sites), disimpan 30 detik supaya request tidak bertanya ke registry
 * setiap kali. Registry tidak terjangkau: daftar terakhir tetap dipakai.
 */
@Slf4j
class SiteTenants {

    static final long TTL_MILLIS = 30_000;

    /** dari yang paling longgar ke paling ketat */
    private static final List<String> STRICTNESS = Arrays.asList(RegistryTenant.ACTIVE, RegistryTenant.READ_ONLY,
            RegistryTenant.PROVISIONING, RegistryTenant.SUSPENDED);

    private final RegistryClient client;

    private final LongSupplier clock;

    private final Map<String, Entry> entries = new ConcurrentHashMap<>();

    SiteTenants(RegistryClient client) {
        this(client, System::currentTimeMillis);
    }

    SiteTenants(RegistryClient client, LongSupplier clock) {
        this.client = client;
        this.clock = clock;
    }

    List<RegistrySite> of(String tenantKey) {
        Entry entry = entries.get(tenantKey);
        long now = clock.getAsLong();
        if (entry != null && now - entry.readAt < TTL_MILLIS) return entry.sites;
        try {
            List<RegistrySite> sites = client.sites(tenantKey);
            List<RegistrySite> value = sites == null ? Collections.emptyList() : sites;
            entries.put(tenantKey, new Entry(now, value));
            return value;
        } catch (RuntimeException e) {
            if (entry == null) throw e;
            log.warn("site tenant {} tidak terbaca dari registry, daftar terakhir dipakai: {}", tenantKey, e.getMessage());
            return entry.sites;
        }
    }

    void evict(String tenantKey) {
        entries.remove(tenantKey);
    }

    /** tenant site: salinan tenant company dengan kunci site, site_id, status paling ketat, dan atribut site */
    static RegistryTenant of(RegistryTenant parent, RegistrySite site, String key) {
        RegistryTenant tenant = new RegistryTenant();
        tenant.setApplicationCode(parent.getApplicationCode());
        tenant.setTenantKey(key);
        tenant.setOnivTenantId(site.getOnivTenantId() == null ? parent.getOnivTenantId() : site.getOnivTenantId());
        tenant.setCompanyId(parent.getCompanyId());
        tenant.setSiteId(site.getSiteId());
        tenant.setCompanyName(parent.getCompanyName());
        tenant.setLoginCode(parent.getLoginCode());
        tenant.setCompanyCode(parent.getCompanyCode());
        tenant.setDbMode(parent.getDbMode());
        boolean siteStricter = rank(site.getStatus()) > rank(parent.getStatus());
        tenant.setStatus(siteStricter ? site.getStatus() : parent.getStatus());
        tenant.setSuspendReason(siteStricter ? site.getSuspendReason() : parent.getSuspendReason());
        tenant.setAttributes(attributes(parent, site));
        tenant.setDatabase(parent.getDatabase());
        tenant.setMove(parent.getMove());
        tenant.setModifiedDate(parent.getModifiedDate());
        return tenant;
    }

    /**
     * atribut tenant site: atribut company, ditimpa atribut site sendiri per kunci (langganan per site: modules, limits,
     * time_zone site). Site tanpa atribut = atribut company.
     */
    static Map<String, Object> attributes(RegistryTenant parent, RegistrySite site) {
        Map<String, Object> out = parent.getAttributes() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(parent.getAttributes());
        if (site.getAttributes() != null) out.putAll(site.getAttributes());
        return out;
    }

    private static int rank(String status) {
        int rank = status == null ? -1 : STRICTNESS.indexOf(status.toUpperCase(Locale.ROOT));
        return rank < 0 ? STRICTNESS.size() : rank;
    }

    private static final class Entry {

        private final long readAt;

        private final List<RegistrySite> sites;

        private Entry(long readAt, List<RegistrySite> sites) {
            this.readAt = readAt;
            this.sites = sites;
        }
    }
}
