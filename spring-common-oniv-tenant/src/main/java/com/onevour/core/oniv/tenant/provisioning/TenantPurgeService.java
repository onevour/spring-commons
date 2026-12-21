package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.DatabasePlacement;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantContext;
import com.onevour.core.oniv.tenant.Tier;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantPools;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.move.TenantRows;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionPurgeRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionPurgeResult;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Hapus permanen tenant yang dicabut oniv (job PURGE setelah masa tunggu, atau "hapus permanen sekarang"). Sama di
 * semua aplikasi; aplikasi hanya menyebut tabelnya lewat {@code TenantDataMover.tables(.., PURGE)} dan membersihkan hal
 * di luar database lewat {@link TenantSeeder#purged}.
 * <p>
 * Pengaman:
 * <ul>
 * <li>tenant dicari dengan tenant key aplikasi (external_id oniv), bukan ULID oniv: ULID site bisa dipakai tenant lain
 * setelah layanan ditambah lagi, sehingga purge lewat ULID bisa menghapus tenant yang salah. Bentuk ULID ditolak 400;</li>
 * <li>ULID oniv di body harus sama dengan oniv_tenant_id tenant di registry (409 TENANT_MISMATCH);</li>
 * <li>hanya tenant SUSPENDED dengan atribut registry {@code removal.purge_after} yang sudah lewat (409
 * TENANT_NOT_REMOVED): tunggakan tagihan tidak pernah lolos;</li>
 * <li>database hanya dihapus bila tier DEDICATED / ISOLATED dan tidak dipakai tenant lain; database bersama = baris saja.</li>
 * </ul>
 * Aman diulang: tenant yang sudah tidak terdaftar atau databasenya sudah tidak ada = ALREADY_PURGED.
 */
@Slf4j
public class TenantPurgeService {

    public static final String REMOVAL = "removal";
    public static final String PURGE_AFTER = "purge_after";

    private static final Pattern ULID = Pattern.compile("^[0-9A-HJKMNP-TV-Za-hjkmnp-tv-z]{26}$");

    private final TenantRouting routing;
    private final TenantPools pools;
    private final TenantDatabaseCreator creator;
    private final TenantRows rows;
    private final TenantSeeder seeder;
    private final Clock clock;
    /** antrean hapus file; null = aplikasi tidak punya TenantFileStore (purge dengan file ditolak) */
    private final FilePurgeQueue files;

    public TenantPurgeService(TenantRouting routing, TenantPools pools, TenantDatabaseCreator creator, TenantRows rows,
                              TenantSeeder seeder, Clock clock) {
        this(routing, pools, creator, rows, seeder, clock, null);
    }

    public TenantPurgeService(TenantRouting routing, TenantPools pools, TenantDatabaseCreator creator, TenantRows rows,
                              TenantSeeder seeder, Clock clock, FilePurgeQueue files) {
        this.routing = routing;
        this.pools = pools;
        this.creator = creator;
        this.rows = rows;
        this.seeder = seeder;
        this.clock = clock;
        this.files = files;
    }

    /**
     * @throws TenantDatabaseException 400 key berupa ULID / ULID body kosong, 409 TENANT_MISMATCH / TENANT_NOT_REMOVED /
     *                                 sedang pindah DB, 501 aplikasi belum mendukung PURGE, 503 node tidak bisa dihubungi
     */
    public ProvisionPurgeResult purge(String tenantKey, ProvisionPurgeRequest request) {
        long started = clock.millis();
        if (tenantKey == null || ULID.matcher(tenantKey).matches()) {
            throw new TenantDatabaseException(400, "purge wajib memakai tenant key aplikasi (external_id), bukan ULID oniv: " + tenantKey);
        }
        String onivTenantId = request == null ? null : request.getOnivTenantId();
        if (onivTenantId == null || onivTenantId.trim().isEmpty()) {
            throw new TenantDatabaseException(400, "oniv_tenant_id wajib diisi");
        }
        Optional<RoutedTenant> found = routing.evict(tenantKey).filter(t -> tenantKey.equals(t.getTenantKey()));
        if (!found.isPresent()) {
            log.info("purge {}: tenant tidak terdaftar, dianggap sudah dihapus", tenantKey);
            return already(tenantKey, null, started);
        }
        RoutedTenant tenant = found.get();
        requirePurgeable(tenant, onivTenantId.trim());
        DatabasePlacement placement = tenant.getPlacement();
        if (placement == null) {
            return already(tenantKey, null, started);
        }
        boolean own = ownsDatabase(tenant);
        if (own && !creator.exists(placement)) {
            log.info("purge {}: database {} sudah tidak ada", tenantKey, placement.poolKey());
            seeder.purged(tenant);
            return already(tenantKey, ProvisionPurgeResult.DROP_DATABASE, started);
        }
        DataSource dataSource = routing.dataSource(tenant);
        int queued = holdFiles(tenantKey, TenantContext.call(tenantKey, () -> seeder.purgeFiles(dataSource, tenant)));
        Runnable afterRows = TenantContext.call(tenantKey, () -> seeder.beforePurge(dataSource, tenant));
        Map<String, Long> deleted = rows.purge(dataSource, tenant);
        String mode = ProvisionPurgeResult.DELETE_ROWS;
        if (own) {
            pools.close(placement.poolKey());
            creator.drop(placement);
            mode = ProvisionPurgeResult.DROP_DATABASE;
        }
        // ** file baru boleh dihapus worker setelah baris tenant pasti terhapus
        if (files != null) files.release(tenantKey, clock.millis());
        if (afterRows != null) afterRows.run();
        seeder.purged(tenant);
        ProvisionPurgeResult result = result(tenantKey, ProvisionPurgeResult.PURGED, mode, deleted, started);
        result.setFilesQueued(queued);
        result.setFilesPending(pending(tenantKey));
        log.info("tenant {} dihapus permanen ({}): {} baris, {} file masuk antrean hapus, alasan {}", tenantKey, mode,
                result.getRows(), queued, request.getReason());
        return result;
    }

    /**
     * simpan file tenant di antrean sebelum baris dihapus (WAITING). Ada file tanpa TenantFileStore = 501, sebelum ada
     * yang terhapus: file tidak boleh tertinggal tanpa pemilik.
     */
    private int holdFiles(String tenantKey, List<TenantFile> found) {
        if (found == null || found.isEmpty()) return 0;
        if (files == null) {
            throw new TenantDatabaseException(501, "tenant " + tenantKey + " punya " + found.size()
                    + " file di luar database, tetapi aplikasi belum menyediakan TenantFileStore");
        }
        files.hold(tenantKey, found, clock.millis());
        return found.size();
    }

    // ** diulang setelah purge yang terputus sesudah baris terhapus: file WAITING tetap dilepas ke worker
    private ProvisionPurgeResult already(String tenantKey, String mode, long started) {
        if (files != null) files.release(tenantKey, clock.millis());
        ProvisionPurgeResult result = result(tenantKey, ProvisionPurgeResult.ALREADY_PURGED, mode, null, started);
        result.setFilesPending(pending(tenantKey));
        return result;
    }

    private long pending(String tenantKey) {
        return files == null ? 0 : files.pending(tenantKey);
    }

    private void requirePurgeable(RoutedTenant tenant, String onivTenantId) {
        String key = tenant.getTenantKey();
        if (!onivTenantId.equals(tenant.getTenant().getOnivTenantId())) {
            throw new TenantDatabaseException(409, "TENANT_MISMATCH: tenant " + key + " milik oniv "
                    + tenant.getTenant().getOnivTenantId() + ", bukan " + onivTenantId);
        }
        if (tenant.isMoving()) {
            throw new TenantDatabaseException(409, "tenant " + key + " sedang maintenance (pindah database), ulangi setelah selesai");
        }
        if (!TenantProvisioningService.SUSPENDED.equalsIgnoreCase(tenant.getTenant().getStatus())) {
            throw new TenantDatabaseException(409, "TENANT_NOT_REMOVED: tenant " + key + " berstatus " + tenant.getTenant().getStatus());
        }
        LocalDate purgeAfter = purgeAfter(tenant);
        // ** tanggal hapus dihitung oniv di zona site; toleransi satu hari untuk beda zona dengan UTC
        LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC)).plusDays(1);
        if (purgeAfter == null || purgeAfter.isAfter(today)) {
            throw new TenantDatabaseException(409, "TENANT_NOT_REMOVED: tenant " + key + " tidak sedang dicabut atau tanggal hapusnya ("
                    + purgeAfter + ") belum lewat");
        }
    }

    private static LocalDate purgeAfter(RoutedTenant tenant) {
        Object removal = tenant.getTenant().getAttributes() == null ? null : tenant.getTenant().getAttributes().get(REMOVAL);
        if (!(removal instanceof Map)) return null;
        Object value = ((Map<?, ?>) removal).get(PURGE_AFTER);
        if (value == null) return null;
        try {
            return LocalDate.parse(value.toString());
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** database tier DEDICATED / ISOLATED yang hanya dipakai tenant ini (dan tenant site-nya) */
    private boolean ownsDatabase(RoutedTenant tenant) {
        if (tenant.getPlacement().getTier() == Tier.SHARED) return false;
        String key = tenant.getTenantKey();
        for (RoutedTenant other : routing.sameDatabase(tenant)) {
            String otherKey = other.getTenantKey();
            if (!otherKey.equals(key) && !otherKey.startsWith(key + "-")) return false;
        }
        return true;
    }

    private ProvisionPurgeResult result(String tenantKey, String status, String mode, Map<String, Long> tables,
                                               long started) {
        ProvisionPurgeResult result = new ProvisionPurgeResult();
        result.setTenantKey(tenantKey);
        result.setStatus(status);
        result.setMode(mode);
        long total = 0;
        if (tables != null) {
            result.getTables().putAll(tables);
            for (long count : tables.values()) total += count;
        }
        result.setRows(total);
        result.setDurationMs(Math.max(0, clock.millis() - started));
        return result;
    }
}
