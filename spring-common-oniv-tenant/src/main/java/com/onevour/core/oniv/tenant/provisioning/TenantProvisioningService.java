package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.DatabasePlacement;
import com.onevour.core.oniv.tenant.NodeCatalog;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantContext;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionCodesRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionHeadOfficeRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionHeadOfficeResult;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSiteRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSiteResult;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSuspendRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantResult;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionMoveUserRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUpdateUserRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUserRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUserResult;
import com.onevour.core.oniv.tenant.provisioning.payload.TenantStatusResult;
import com.onevour.core.registry.model.RegistryDatabase;
import com.onevour.core.registry.model.RegistryMove;
import com.onevour.core.registry.model.RegistryNode;
import com.onevour.core.registry.model.RegistryTenant;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Langkah provisioning yang sama di semua aplikasi integrasi oniv. oniv-account satu-satunya penulis registry; library
 * hanya membaca registry, membuat database fisik, menjalankan {@link TenantSchema}, lalu memanggil {@link TenantSeeder}
 * untuk data bisnis. Semua langkah idempoten.
 */
@Slf4j
public class TenantProvisioningService {

    public static final String ACTIVE = "ACTIVE";
    public static final String SUSPENDED = "SUSPENDED";
    public static final String READ_ONLY = "READ_ONLY";

    private final TenantRouting routing;
    private final NodeCatalog catalog;
    private final TenantDatabaseCreator creator;
    private final TenantSchema schema;
    private final TenantSeeder seeder;

    public TenantProvisioningService(TenantRouting routing, NodeCatalog catalog, TenantDatabaseCreator creator,
                                     TenantSchema schema, TenantSeeder seeder) {
        this.routing = routing;
        this.catalog = catalog;
        this.creator = creator;
        this.schema = schema;
        this.seeder = seeder;
    }

    /**
     * Tenant baru: database di node pilihan oniv (sudah terdaftar = database lama dipakai), tabel, lalu data awal.
     * external_id balikan seeder = tenant key registry.
     */
    public ProvisionTenantResult create(ProvisionTenantRequest request) {
        if (request.getTenantId() == null || request.getTenantId().trim().isEmpty()) {
            throw new TenantDatabaseException(400, "tenant_id wajib diisi");
        }
        Optional<RoutedTenant> existing = routing.findByOnivTenantId(request.getTenantId());
        DatabasePlacement placement = existing.map(RoutedTenant::getPlacement)
                .orElseGet(() -> DatabasePlacement.fromPayload(request.getDatabase(), catalog.getEngine()));
        if (placement == null || placement.getName() == null) {
            throw new TenantDatabaseException(400, "database.name wajib diisi oniv-account");
        }
        creator.ensure(placement);
        RoutedTenant pending = new RoutedTenant(pendingTenant(request, placement, existing), placement);
        String knownKey = existing.isPresent() ? existing.get().getTenantKey() : seeder.tenantKey(request);
        if (existing.isEmpty() && knownKey != null) {
            pending.getTenant().setTenantKey(knownKey);
            routing.put(pending.getTenant());
        }
        DataSource dataSource = routing.dataSource(pending);
        schema.migrate(dataSource, pending);
        ProvisionTenantResult result = knownKey == null ? seeder.seed(dataSource, pending, request)
                : TenantContext.callProvisioning(knownKey, () -> seeder.seed(dataSource, pending, request));
        if (result == null || result.getExternalId() == null || result.getExternalId().trim().isEmpty()) {
            throw new IllegalStateException("TenantSeeder.seed wajib mengisi external_id");
        }
        if (existing.isEmpty() && knownKey == null) {
            pending.getTenant().setTenantKey(result.getExternalId());
            // ** site utama aplikasi dengan banyak site per tenant: "TENANT-SITE" bisa dipakai sebelum registry menulisnya
            if (pending.getTenant().getSiteId() == null) pending.getTenant().setSiteId(result.getSiteId());
            routing.put(pending.getTenant());
        }
        log.info("tenant oniv {} siap: {} di {}", request.getTenantId(), result.getExternalId(), placement.poolKey());
        return result;
    }

    public void modules(String id, Set<String> modules) {
        RoutedTenant tenant = writable(require(id));
        within(tenant, () -> seeder.modules(routing.dataSource(tenant), tenant, modules == null ? Collections.emptySet() : modules));
    }

    public void limits(String id, Map<String, Object> limits) {
        RoutedTenant tenant = writable(require(id));
        within(tenant, () -> seeder.limits(routing.dataSource(tenant), tenant, limits == null ? Collections.emptyMap() : limits));
    }

    public void siteModules(String id, String siteId, Set<String> modules) {
        RoutedTenant tenant = writable(require(id));
        within(tenant, () -> seeder.siteModules(routing.dataSource(tenant), tenant, siteId,
                modules == null ? Collections.emptySet() : modules));
    }

    public void siteLimits(String id, String siteId, Map<String, Object> limits) {
        RoutedTenant tenant = writable(require(id));
        within(tenant, () -> seeder.siteLimits(routing.dataSource(tenant), tenant, siteId,
                limits == null ? Collections.emptyMap() : limits));
    }

    public String codes(String id, ProvisionCodesRequest request) {
        RoutedTenant tenant = writable(require(id));
        return TenantContext.callProvisioning(tenant.getTenantKey(), () -> seeder.codes(routing.dataSource(tenant), tenant, request));
    }

    /** status registry sudah ditulis oniv; cache dibaca ulang lalu hook dipanggil */
    public void suspend(String id, ProvisionSuspendRequest request) {
        String mode = request == null || request.getMode() == null ? SUSPENDED : request.getMode().trim().toUpperCase(Locale.ROOT);
        if (!SUSPENDED.equals(mode) && !READ_ONLY.equals(mode)) {
            throw new TenantDatabaseException(400, "mode harus SUSPENDED atau READ_ONLY");
        }
        statusChanged(id, mode);
    }

    public void resume(String id) {
        statusChanged(id, ACTIVE);
    }

    public TenantStatusResult status(String id) {
        RoutedTenant tenant = require(id);
        RegistryTenant registry = tenant.getTenant();
        TenantStatusResult result = new TenantStatusResult();
        result.setTenantKey(registry.getTenantKey());
        result.setStatus(registry.getStatus());
        DatabasePlacement placement = tenant.getPlacement();
        if (placement != null) {
            result.setDbKey(placement.getSentKey());
            result.setDatabaseName(placement.getName());
        }
        RegistryMove move = registry.getMove();
        if (move != null) {
            result.setMoveStatus(move.getStatus());
            result.setMoveError(move.getError());
        }
        return result;
    }

    /** baca ulang tenant dari registry sekarang (setelah oniv menulis registry) */
    public void evict(String id) {
        RoutedTenant tenant = require(id);
        routing.evict(tenant.getTenantKey());
    }

    /** aplikasi per site: site baru didaftarkan sebagai tenant di database company-nya sebelum hook dipanggil */
    public ProvisionSiteResult addSite(String id, ProvisionSiteRequest request) {
        RoutedTenant parent = writable(require(id));
        String siteKey = seeder.siteTenantKey(parent, request);
        if (siteKey == null) {
            return TenantContext.callProvisioning(parent.getTenantKey(), () -> seeder.addSite(routing.dataSource(parent), parent, request));
        }
        RoutedTenant site = routing.find(siteKey).orElseGet(() -> routing.put(siteTenant(parent, siteKey, request)));
        return TenantContext.callProvisioning(siteKey, () -> seeder.addSite(routing.dataSource(site), site, request));
    }

    public void updateSite(String id, String siteId, ProvisionSiteRequest request) {
        RoutedTenant tenant = writable(require(id));
        within(tenant, () -> seeder.updateSite(routing.dataSource(tenant), tenant, siteId, request));
    }

    /**
     * pindah HO company produk. tenant_id oniv di registry harus HO lama (belum pindah) atau HO baru (langkah registry
     * oniv sudah jalan, panggilan ulang / batal); selain itu 409 TENANT_MISMATCH.
     */
    public ProvisionHeadOfficeResult headOffice(String id, ProvisionHeadOfficeRequest request) {
        if (request == null || blank(request.getFromTenantId()) || blank(request.getToTenantId())
                || blank(request.getFromSiteId()) || blank(request.getToSiteId()) || blank(request.getMoveId())) {
            throw new TenantDatabaseException(400, "move_id, from_tenant_id, to_tenant_id, from_site_id, to_site_id wajib diisi");
        }
        RoutedTenant tenant = writable(require(id));
        String owner = tenant.getTenant().getOnivTenantId();
        if (owner != null && !owner.equals(request.getFromTenantId()) && !owner.equals(request.getToTenantId())) {
            throw new TenantDatabaseException(409, "TENANT_MISMATCH: tenant " + tenant.getTenantKey() + " milik " + owner
                    + ", bukan " + request.getFromTenantId());
        }
        // oniv membuat tenant READ_ONLY selama pindah pusat, lalu meminta aplikasi mengubah datanya: tulis diizinkan
        ProvisionHeadOfficeResult result = TenantContext.callProvisioning(tenant.getTenantKey(),
                () -> seeder.headOfficeMoved(routing.dataSource(tenant), tenant, request));
        log.info("tenant {} kantor pusat {} -> {} (pindah {}): {}", tenant.getTenantKey(), request.getFromSiteId(),
                request.getToSiteId(), request.getMoveId(), result == null ? null : result.getStatus());
        return result == null ? new ProvisionHeadOfficeResult(ProvisionHeadOfficeResult.DONE) : result;
    }

    public void siteStatus(String id, String siteId, String status, String reason) {
        RoutedTenant tenant = writable(require(id));
        within(tenant, () -> seeder.siteStatus(routing.dataSource(tenant), tenant, siteId, status, reason));
    }

    public ProvisionUserResult createUser(String id, ProvisionUserRequest request) {
        RoutedTenant tenant = writable(require(id));
        return TenantContext.callProvisioning(tenant.getTenantKey(), () -> seeder.createUser(routing.dataSource(tenant), tenant, request));
    }

    /** siteId null = seluruh tenant (oniv lama) */
    public void userActive(String id, String accountId, String siteId, boolean active) {
        RoutedTenant tenant = writable(require(id));
        within(tenant, () -> seeder.userActive(routing.dataSource(tenant), tenant, accountId, siteId, active));
    }

    /** MOVE_USER: akun lama di path; body wajib account_id baru yang berbeda */
    public ProvisionUserResult moveUser(String id, String previousAccountId, ProvisionMoveUserRequest request) {
        if (request == null || blank(request.getAccountId())) throw new TenantDatabaseException(400, "account_id wajib diisi");
        if (!blank(request.getPreviousAccountId()) && !request.getPreviousAccountId().equals(previousAccountId)) {
            throw new TenantDatabaseException(400, "previous_account_id body tidak sama dengan path");
        }
        if (request.getAccountId().equals(previousAccountId)) {
            throw new TenantDatabaseException(400, "account_id baru sama dengan previous_account_id");
        }
        request.setPreviousAccountId(previousAccountId);
        RoutedTenant tenant = writable(require(id));
        return TenantContext.callProvisioning(tenant.getTenantKey(),
                () -> seeder.moveUser(routing.dataSource(tenant), tenant, previousAccountId, request));
    }

    /** UPDATE_USER: account_id body (bila ada) wajib sama dengan path */
    public void updateUser(String id, String accountId, ProvisionUpdateUserRequest request) {
        if (request == null) throw new TenantDatabaseException(400, "body wajib diisi");
        if (!blank(request.getAccountId()) && !request.getAccountId().equals(accountId)) {
            throw new TenantDatabaseException(400, "account_id body tidak sama dengan path");
        }
        request.setAccountId(accountId);
        RoutedTenant tenant = writable(require(id));
        within(tenant, () -> seeder.updateUser(routing.dataSource(tenant), tenant, accountId, request));
    }

    private static boolean blank(String value) {
        return value == null || value.trim().isEmpty();
    }

    /** tenant sedang pindah DB = maintenance: 409 supaya oniv mengulang job setelah pindah selesai */
    private static RoutedTenant writable(RoutedTenant tenant) {
        if (tenant.isMoving()) {
            throw new TenantDatabaseException(409, "tenant " + tenant.getTenantKey() + " sedang maintenance (pindah database), ulangi setelah selesai");
        }
        return tenant;
    }

    /**
     * hook aplikasi untuk perintah oniv: boleh menulis walau tenant READ_ONLY (oniv yang membuatnya READ_ONLY, mis.
     * saat pindah kantor pusat atau tagihan belum dibayar, lalu tetap mengirim status / modul / site / pengguna)
     */
    private static void within(RoutedTenant tenant, Runnable work) {
        TenantContext.runProvisioning(tenant.getTenantKey(), work);
    }

    /** {id} di path: tenant key registry (external_id) atau tenant_id oniv */
    public RoutedTenant require(String id) {
        return routing.find(id)
                .or(() -> routing.findByOnivTenantId(id))
                .orElseThrow(() -> new TenantDatabaseException(404, "tenant " + id + " tidak terdaftar di registry"));
    }

    private void statusChanged(String id, String status) {
        RoutedTenant tenant = require(id);
        RoutedTenant fresh = writable(routing.evict(tenant.getTenantKey()).orElse(tenant));
        within(fresh, () -> seeder.statusChanged(routing.dataSource(fresh), fresh, status));
        log.info("tenant {} status {}", fresh.getTenantKey(), status);
    }

    private static RegistryTenant siteTenant(RoutedTenant parent, String siteKey, ProvisionSiteRequest request) {
        RegistryTenant source = parent.getTenant();
        RegistryTenant tenant = new RegistryTenant();
        tenant.setTenantKey(siteKey);
        tenant.setOnivTenantId(request.getTenantId());
        tenant.setCompanyId(source.getCompanyId());
        tenant.setCompanyCode(source.getCompanyCode());
        tenant.setCompanyName(source.getCompanyName());
        tenant.setDbMode(source.getDbMode());
        tenant.setStatus(ACTIVE);
        tenant.setDatabase(source.getDatabase());
        tenant.setModifiedDate(0L);
        return tenant;
    }

    /**
     * isi cache sementara sampai oniv mendaftarkan tenant di registry; modified_date 0 sehingga data registry selalu
     * menggantikannya.
     */
    private static RegistryTenant pendingTenant(ProvisionTenantRequest request, DatabasePlacement placement,
                                                Optional<RoutedTenant> existing) {
        if (existing.isPresent()) return existing.get().getTenant();
        RegistryNode node = new RegistryNode();
        node.setNodeKey(placement.getNodeKey());
        node.setEngine(placement.getEngine().name().toLowerCase(Locale.ROOT));
        node.setHost(placement.getHost());
        node.setPort(placement.getPort());
        node.setTier(placement.getTier().name());
        RegistryDatabase database = new RegistryDatabase();
        database.setDbKey(placement.getName());
        database.setDatabaseName(placement.getName());
        database.setNode(node);
        RegistryTenant tenant = new RegistryTenant();
        tenant.setOnivTenantId(request.getTenantId());
        tenant.setCompanyCode(request.getCompanyCode());
        tenant.setCompanyName(request.getCompanyName());
        tenant.setDbMode(request.getDbMode());
        tenant.setStatus(ACTIVE);
        tenant.setDatabase(database);
        tenant.setModifiedDate(0L);
        return tenant;
    }
}
