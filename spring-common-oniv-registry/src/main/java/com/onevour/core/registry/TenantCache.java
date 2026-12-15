package com.onevour.core.registry;

import com.onevour.core.registry.model.RegistryPage;
import com.onevour.core.registry.model.RegistryTenant;
import lombok.extern.slf4j.Slf4j;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * cache semua tenant satu aplikasi. Start: muat semua dari registry lalu tulis snapshot; registry tidak terjangkau =
 * muat dari snapshot. Refresh berkala: delta modified_date_from (mundur refreshOverlap). Tenant yang tidak ada di cache
 * ditanya ke registry sekali, hasil kosong diingat sebentar supaya kunci asing tidak membanjiri registry.
 */
@Slf4j
public class TenantCache {

    public static final Duration MISS_TTL = Duration.ofSeconds(30);

    private final RegistryClient client;

    private final TenantSnapshot snapshot;

    private final Duration overlap;

    private final int pageSize;

    private final Clock clock;

    private final Map<String, RegistryTenant> tenants = new ConcurrentHashMap<>();

    private final Map<String, Long> misses = new ConcurrentHashMap<>();

    private final List<TenantChangeListener> listeners = new CopyOnWriteArrayList<>();

    private volatile long watermark;

    /** true selama isi cache dari snapshot; refresh berikutnya memuat ulang semua */
    private volatile boolean fromSnapshot;

    public TenantCache(RegistryClient client, TenantSnapshot snapshot, Duration overlap, int pageSize) {
        this(client, snapshot, overlap, pageSize, Clock.systemUTC());
    }

    TenantCache(RegistryClient client, TenantSnapshot snapshot, Duration overlap, int pageSize, Clock clock) {
        this.client = client;
        this.snapshot = snapshot;
        this.overlap = overlap;
        this.pageSize = pageSize;
        this.clock = clock;
    }

    /**
     * @throws IllegalStateException registry tidak terjangkau dan snapshot tidak ada
     */
    public synchronized void start() {
        try {
            reloadAll(false);
            log.info("registry {}: {} tenant dimuat", client.getApplication(), tenants.size());
        } catch (RegistryException e) {
            Optional<TenantSnapshot.Content> saved = Objects.isNull(snapshot) ? Optional.empty() : snapshot.read();
            if (saved.isEmpty()) {
                throw new IllegalStateException("registry tidak terjangkau dan snapshot tidak ada: " + e.getMessage(), e);
            }
            loadSnapshot(saved.get());
            log.warn("registry {} tidak terjangkau ({}): {} tenant dari snapshot {}", client.getApplication(),
                    e.getMessage(), tenants.size(), snapshot.getFile());
        }
    }

    /** delta refresh; gagal hanya di-log, isi cache tetap */
    public synchronized void refresh() {
        try {
            if (fromSnapshot) {
                reloadAll(true);
                log.info("registry {} terjangkau lagi: {} tenant dimuat ulang", client.getApplication(), tenants.size());
                return;
            }
            refreshDelta();
        } catch (RegistryException e) {
            log.warn("refresh registry {} gagal, cache lama dipakai: {}", client.getApplication(), e.getMessage());
        }
    }

    public void addListener(TenantChangeListener listener) {
        listeners.add(listener);
    }

    public boolean isFromSnapshot() {
        return fromSnapshot;
    }

    public long getWatermark() {
        return watermark;
    }

    /** semua tenant di cache */
    public List<RegistryTenant> all() {
        return new ArrayList<>(tenants.values());
    }

    /** dari cache; tidak ada = tanya registry sekali (hasil kosong diingat {@link #MISS_TTL}) */
    public Optional<RegistryTenant> find(String tenantKey) {
        if (Objects.isNull(tenantKey)) {
            return Optional.empty();
        }
        RegistryTenant cached = tenants.get(tenantKey);
        if (Objects.nonNull(cached)) {
            return Optional.of(cached);
        }
        return fetchMissing(tenantKey);
    }

    public Optional<RegistryTenant> findByOnivTenantId(String onivTenantId) {
        if (Objects.isNull(onivTenantId)) {
            return Optional.empty();
        }
        for (RegistryTenant tenant : tenants.values()) {
            if (onivTenantId.equals(tenant.getOnivTenantId())) {
                return Optional.of(tenant);
            }
        }
        return Optional.empty();
    }

    /** login_code tidak membedakan huruf besar / kecil */
    public Optional<RegistryTenant> findByLoginCode(String loginCode) {
        if (Objects.isNull(loginCode)) {
            return Optional.empty();
        }
        String wanted = loginCode.trim().toLowerCase(Locale.ROOT);
        for (RegistryTenant tenant : tenants.values()) {
            if (wanted.equals(tenant.getLoginCode())) {
                return Optional.of(tenant);
            }
        }
        return Optional.empty();
    }

    public Optional<RegistryTenant> findByCompanyCode(String companyCode) {
        if (Objects.isNull(companyCode)) {
            return Optional.empty();
        }
        for (RegistryTenant tenant : tenants.values()) {
            if (companyCode.equals(tenant.getCompanyCode())) {
                return Optional.of(tenant);
            }
        }
        return Optional.empty();
    }

    /** pasang hasil tulis ke registry (PUT / status / move) supaya cache langsung sama tanpa menunggu refresh */
    public void put(RegistryTenant tenant) {
        boolean changed = apply(tenant);
        if (changed) {
            saveSnapshot();
        }
    }

    private Optional<RegistryTenant> fetchMissing(String tenantKey) {
        Long missUntil = misses.get(tenantKey);
        boolean recentlyMissed = Objects.nonNull(missUntil) && missUntil > clock.millis();
        if (recentlyMissed) {
            return Optional.empty();
        }
        try {
            Optional<RegistryTenant> fetched = client.tenant(tenantKey);
            if (fetched.isEmpty()) {
                misses.put(tenantKey, clock.millis() + MISS_TTL.toMillis());
                return Optional.empty();
            }
            put(fetched.get());
            return Optional.of(tenants.get(tenantKey));
        } catch (RegistryException e) {
            log.warn("tenant {} tidak ada di cache dan registry gagal: {}", tenantKey, e.getMessage());
            return Optional.empty();
        }
    }

    private void reloadAll(boolean notify) {
        List<RegistryTenant> loaded = fetchAll(null);
        Map<String, RegistryTenant> before = Map.copyOf(tenants);
        tenants.clear();
        long newest = 0L;
        for (RegistryTenant tenant : loaded) {
            tenants.put(tenant.getTenantKey(), tenant);
            newest = Math.max(newest, tenant.modifiedMillis());
        }
        watermark = newest;
        fromSnapshot = false;
        misses.clear();
        saveSnapshot();
        if (notify) {
            notifyChanged(before, loaded);
        }
    }

    private void refreshDelta() {
        Long from = Math.max(0L, watermark - overlap.toMillis());
        List<RegistryTenant> changed = fetchAll(from);
        boolean any = false;
        for (RegistryTenant tenant : changed) {
            any = apply(tenant) || any;
        }
        if (any) {
            saveSnapshot();
        }
    }

    private List<RegistryTenant> fetchAll(Long modifiedFrom) {
        List<RegistryTenant> result = new ArrayList<>();
        int page = 0;
        while (true) {
            RegistryPage<RegistryTenant> current = client.tenantPage(page, pageSize, modifiedFrom);
            result.addAll(current.getValues());
            boolean lastPage = current.isLast() || current.getValues().isEmpty();
            if (lastPage) {
                return result;
            }
            page++;
        }
    }

    /** @return true bila isi cache berubah; versi lebih tua dari cache diabaikan (delta yang tumpang tindih) */
    private boolean apply(RegistryTenant tenant) {
        RegistryTenant before = tenants.get(tenant.getTenantKey());
        boolean older = Objects.nonNull(before) && tenant.modifiedMillis() < before.modifiedMillis();
        boolean same = Objects.nonNull(before) && tenant.modifiedMillis() == before.modifiedMillis();
        watermark = Math.max(watermark, tenant.modifiedMillis());
        if (older || same) {
            return false;
        }
        tenants.put(tenant.getTenantKey(), tenant);
        misses.remove(tenant.getTenantKey());
        fireChange(before, tenant);
        return true;
    }

    private void notifyChanged(Map<String, RegistryTenant> before, Collection<RegistryTenant> loaded) {
        for (RegistryTenant tenant : loaded) {
            RegistryTenant previous = before.get(tenant.getTenantKey());
            boolean changed = Objects.isNull(previous) || previous.modifiedMillis() != tenant.modifiedMillis();
            if (changed) {
                fireChange(previous, tenant);
            }
        }
    }

    private void fireChange(RegistryTenant before, RegistryTenant after) {
        for (TenantChangeListener listener : listeners) {
            try {
                listener.onChange(before, after);
            } catch (RuntimeException e) {
                log.warn("listener tenant {} gagal: {}", after.getTenantKey(), e.getMessage(), e);
            }
        }
    }

    private void loadSnapshot(TenantSnapshot.Content content) {
        tenants.clear();
        for (RegistryTenant tenant : content.getTenants()) {
            tenants.put(tenant.getTenantKey(), tenant);
        }
        watermark = content.getWatermark();
        fromSnapshot = true;
    }

    private void saveSnapshot() {
        if (Objects.nonNull(snapshot)) {
            snapshot.write(tenants.values(), watermark);
        }
    }
}
