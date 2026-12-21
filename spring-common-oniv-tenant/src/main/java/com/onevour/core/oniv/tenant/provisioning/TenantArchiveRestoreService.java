package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantContext;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.archive.TenantArchiver;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;

/**
 * Pulihkan arsip purge (prosedur staff, dua orang): tenant dibuat ulang oniv dengan tenant key yang sama, skemanya sudah
 * dimigrasi dan masih kosong; baris lalu file storage dikembalikan dari arsip. Arsip lewat masa simpan sudah dihapus.
 */
@Slf4j
public class TenantArchiveRestoreService {

    private final TenantRouting routing;
    private final TenantArchiver archiver;
    /** null = file storage tidak ikut dipulihkan (aplikasi tanpa TenantFileStore) */
    private final TenantFileStore files;

    public TenantArchiveRestoreService(TenantRouting routing, TenantArchiver archiver, TenantFileStore files) {
        this.routing = routing;
        this.archiver = archiver;
        this.files = files;
    }

    public Map<String, Long> restore(String tenantKey, String archiveId) {
        RoutedTenant tenant = routing.evict(tenantKey).filter(t -> tenantKey.equals(t.getTenantKey()))
                .orElseThrow(() -> new TenantDatabaseException(404, "tenant " + tenantKey + " belum dibuat ulang; buat dulu lewat oniv"));
        if (tenant.isMoving()) throw new TenantDatabaseException(409, "tenant " + tenantKey + " sedang pindah database");
        log.warn("pulihkan arsip {} ke tenant {} dimulai", archiveId, tenantKey);
        return TenantContext.call(tenantKey, () -> archiver.restore(archiveId, routing.dataSource(tenant), tenant, files));
    }
}
