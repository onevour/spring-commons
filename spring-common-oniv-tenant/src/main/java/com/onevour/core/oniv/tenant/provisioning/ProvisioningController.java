package com.onevour.core.oniv.tenant.provisioning;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.MoveTlsException;
import com.onevour.core.oniv.tenant.move.FullCopyEstimate;
import com.onevour.core.oniv.tenant.move.OnlineMoveNotSuitableException;
import com.onevour.core.oniv.tenant.move.TenantMoveService;
import com.onevour.core.oniv.tenant.move.TenantRows;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionCodesRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionHeadOfficeRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionHeadOfficeResult;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionCodesResult;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionModulesRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionPurgeRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionPurgeResult;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionMoveRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSiteRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSiteResult;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSuspendRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantResult;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionMoveUserRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUpdateUserRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUserRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUserResult;
import com.onevour.core.oniv.tenant.provisioning.payload.TenantSizeResult;
import com.onevour.core.oniv.tenant.provisioning.payload.TenantStatusResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import com.onevour.core.oniv.tenant.export.TenantExportService;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionExportRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionExportResult;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUserActiveRequest;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Provisioning API baku semua aplikasi integrasi oniv: URL /api/internal/provisioning/tenants/... (lihat
 * {@link ProvisioningPath}). Didaftarkan auto-configuration; aplikasi tidak menulis controller provisioning sendiri. Endpoint fitur yang
 * tidak dipakai aplikasi menjawab 501.
 */
@Slf4j
@RestController
@RequestMapping(path = "${" + ProvisioningPath.PROPERTY + ":" + ProvisioningPath.URL + "}")
public class ProvisioningController {

    private static final ObjectMapper JSON = new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private final ProvisioningKeyGuard guard;
    private final TenantProvisioningService service;
    private final TenantMoveService moves;
    private final TenantPurgeService purges;
    /** null = ukuran tenant tidak tersedia (501) */
    private final TenantSizeService sizes;
    /** null = arsip tidak aktif (pulihkan 501) */
    private final TenantArchiveRestoreService restores;
    /** null = ekspor tidak aktif (404 NOT_IMPLEMENTED) */
    private final TenantExportService exports;

    public ProvisioningController(ProvisioningKeyGuard guard, TenantProvisioningService service, TenantMoveService moves,
                                  TenantPurgeService purges) {
        this(guard, service, moves, purges, null, null);
    }

    public ProvisioningController(ProvisioningKeyGuard guard, TenantProvisioningService service, TenantMoveService moves,
                                  TenantPurgeService purges, TenantSizeService sizes, TenantArchiveRestoreService restores) {
        this(guard, service, moves, purges, sizes, restores, null);
    }

    public ProvisioningController(ProvisioningKeyGuard guard, TenantProvisioningService service, TenantMoveService moves,
                                  TenantPurgeService purges, TenantSizeService sizes, TenantArchiveRestoreService restores,
                                  TenantExportService exports) {
        this.exports = exports;
        this.guard = guard;
        this.service = service;
        this.moves = moves;
        this.purges = purges;
        this.sizes = sizes;
        this.restores = restores;
    }

    @PostMapping("/tenants")
    public ProvisionTenantResult create(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                        @RequestBody ProvisionTenantRequest request) {
        guard.check(key);
        return service.create(request);
    }

    @GetMapping("/tenants/{id}")
    public TenantStatusResult status(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                     @PathVariable("id") String id) {
        guard.check(key);
        RoutedTenant tenant = service.require(id);
        return moves.status(tenant.getTenantKey()).orElseGet(() -> service.status(id));
    }

    @PutMapping("/tenants/{id}/modules")
    public ResponseEntity<Void> modules(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                        @PathVariable("id") String id, @RequestBody ProvisionModulesRequest request) {
        guard.check(key);
        service.modules(id, request.getModules());
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/tenants/{id}/limits")
    public ResponseEntity<Void> limits(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                       @PathVariable("id") String id, @RequestBody Map<String, Object> limits) {
        guard.check(key);
        service.limits(id, limits);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/tenants/{id}/codes")
    public ProvisionCodesResult codes(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                      @PathVariable("id") String id, @RequestBody ProvisionCodesRequest request) {
        guard.check(key);
        ProvisionCodesResult result = new ProvisionCodesResult();
        result.setSiteId(service.codes(id, request));
        return result;
    }

    @PostMapping("/tenants/{id}/suspend")
    public ResponseEntity<Void> suspend(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                        @PathVariable("id") String id,
                                        @RequestBody(required = false) ProvisionSuspendRequest request) {
        guard.check(key);
        service.suspend(id, request);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/tenants/{id}/resume")
    public ResponseEntity<Void> resume(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                       @PathVariable("id") String id) {
        guard.check(key);
        service.resume(id);
        return ResponseEntity.noContent().build();
    }

    /** dijawab 202 segera; hasil dibaca lewat GET /tenants/{id} */
    @PostMapping("/tenants/{id}/move")
    public ResponseEntity<Void> move(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                     @PathVariable("id") String id, @RequestBody ProvisionMoveRequest request) {
        guard.check(key);
        moves.move(service.require(id), request.getDatabase(), request.isOnlineMove(), request.isTlsRequiredMove());
        return ResponseEntity.accepted().build();
    }

    /**
     * pindah online: oniv sudah mencatat MOVING di registry setelah GET status READY; dijawab 202 segera, hasil
     * (DONE / FAILED) dibaca lewat GET /tenants/{id}
     */
    @PostMapping("/tenants/{id}/move/cutover")
    public ResponseEntity<Void> cutover(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                        @PathVariable("id") String id) {
        guard.check(key);
        moves.cutover(service.require(id));
        return ResponseEntity.accepted().build();
    }

    @PostMapping("/tenants/{id}/placement/evict")
    public ResponseEntity<Void> evict(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                      @PathVariable("id") String id) {
        guard.check(key);
        service.evict(id);
        return ResponseEntity.noContent().build();
    }

    /**
     * hapus permanen tenant yang dicabut (setelah masa tunggu atau "hapus permanen sekarang"). {id} = tenant key aplikasi
     * (external_id oniv), bukan ULID; body {oniv_tenant_id} sebagai pengaman. Lihat {@link TenantPurgeService}.
     */
    @PostMapping("/tenants/{id}/purge")
    public ResponseEntity<ProvisionPurgeResult> purge(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                                      @PathVariable("id") String id,
                                                      @RequestBody(required = false) ProvisionPurgeRequest request) {
        guard.check(key);
        ProvisionPurgeResult result = purges.purge(id, request);
        // ** 202 = job masih berjalan di aplikasi; oniv membaca status lewat GET sampai PURGED / FAILED
        if (ProvisionPurgeResult.PURGING.equals(result.getStatus())) return ResponseEntity.accepted().body(result);
        return ResponseEntity.ok(result);
    }

    /** status job purge: PURGING (tahap, baris terhapus per tabel), PURGED, FAILED (error); 404 = belum pernah dipurge */
    @GetMapping("/tenants/{id}/purge")
    public ProvisionPurgeResult purgeStatus(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                            @PathVariable("id") String id) {
        guard.check(key);
        return purges.status(id).orElseThrow(() -> new TenantDatabaseException(404, "belum ada purge untuk tenant " + id));
    }

    /** ukuran data tenant (oniv: peringatan tenant besar) */
    @GetMapping("/tenants/{id}/size")
    public TenantSizeResult size(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                 @PathVariable("id") String id) {
        guard.check(key);
        if (sizes == null) throw new NotSupportedException("size");
        return sizes.size(id);
    }

    /**
     * pulihkan arsip purge ke tenant yang sudah dibuat ulang dengan tenant key sama dan masih kosong (prosedur staff,
     * lihat README "Arsip tenant")
     */
    @PostMapping("/tenants/{id}/archives/{archiveId}/restore")
    public Map<String, Object> restore(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                       @PathVariable("id") String id, @PathVariable("archiveId") String archiveId) {
        guard.check(key);
        if (restores == null) throw new NotSupportedException("archive restore");
        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Long> tables = restores.restore(id, archiveId);
        long rows = 0;
        for (long each : tables.values()) rows += each;
        body.put("tenant_key", id);
        body.put("archive_id", archiveId);
        body.put("rows", rows);
        body.put("tables", tables);
        return body;
    }

    @PostMapping("/tenants/{id}/sites")
    public ProvisionSiteResult addSite(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                       @PathVariable("id") String id, @RequestBody ProvisionSiteRequest request) {
        guard.check(key);
        return service.addSite(id, request);
    }

    /** pindah kantor pusat company produk; {id} = tenant key aplikasi (external_id) atau tenant_id oniv */
    @PostMapping("/tenants/{id}/head-office")
    public ProvisionHeadOfficeResult headOffice(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                                @PathVariable("id") String id, @RequestBody ProvisionHeadOfficeRequest request) {
        guard.check(key);
        return service.headOffice(id, request);
    }

    /**
     * ekspor data tenant untuk pelanggan (ZIP CSV + file); {id} = tenant key aplikasi. 202 = berjalan di belakang, oniv
     * membaca status lewat GET sampai READY / FAILED. Lihat {@link TenantExportService}.
     */
    @PostMapping("/tenants/{id}/exports")
    public ResponseEntity<ProvisionExportResult> export(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                                        @PathVariable("id") String id, @RequestBody ProvisionExportRequest request) {
        guard.check(key);
        ProvisionExportResult result = exports().start(id, request);
        if (ProvisionExportResult.RUNNING.equals(result.getStatus()) || ProvisionExportResult.QUEUED.equals(result.getStatus())) return ResponseEntity.accepted().body(result);
        return ResponseEntity.ok(result);
    }

    @GetMapping("/tenants/{id}/exports/{exportId}")
    public ProvisionExportResult exportStatus(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                              @PathVariable("id") String id, @PathVariable("exportId") String exportId) {
        guard.check(key);
        return exports().status(id, exportId);
    }

    /**
     * isi part ZIP ekspor READY (dialirkan oniv-account ke pelanggan lewat tautan rahasia). Sinkron (bukan async) supaya
     * file besar tidak terputus oleh batas waktu async; mendukung HTTP Range (unduhan dilanjutkan) bila ukuran file
     * diketahui storage.
     */
    @GetMapping(value = "/tenants/{id}/exports/{exportId}/file")
    public ResponseEntity<org.springframework.core.io.Resource> exportFile(
            @RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key, @PathVariable("id") String id,
            @PathVariable("exportId") String exportId, @org.springframework.web.bind.annotation.RequestParam(value = "part", defaultValue = "1") int part)
            throws IOException {
        guard.check(key);
        TenantExportService service = exports();
        String storageKey = service.partKey(id, exportId, part);
        com.onevour.core.oniv.tenant.export.TenantExportStorage storage = service.storage();
        long size = storage.size(storageKey);
        String filename = id + "-" + com.onevour.core.oniv.tenant.export.TenantExporter.file(exportId, part);
        org.springframework.core.io.Resource body = size >= 0 ? new ExportPartResource(storage, storageKey, size, filename)
                : new org.springframework.core.io.InputStreamResource(storage.open(storageKey));
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/zip"))
                .header("Accept-Ranges", size >= 0 ? "bytes" : "none")
                .header("Content-Disposition", "attachment; filename=\"" + filename + "\"").body(body);
    }

    /**
     * tautan langsung part ZIP di bucket ekspor (presigned, berlaku {@code ttl_seconds}, paling lama 1 jam). Storage tanpa
     * tautan langsung (folder lokal) = 404 NOT_IMPLEMENTED: oniv mengalirkan lewat {@code .../file}.
     */
    @GetMapping("/tenants/{id}/exports/{exportId}/link")
    public Map<String, Object> exportLink(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                          @PathVariable("id") String id, @PathVariable("exportId") String exportId,
                                          @org.springframework.web.bind.annotation.RequestParam(value = "part", defaultValue = "1") int part,
                                          @org.springframework.web.bind.annotation.RequestParam(value = "ttl_seconds", defaultValue = "300") long ttlSeconds,
                                          @org.springframework.web.bind.annotation.RequestParam(value = "filename", required = false) String filename) {
        guard.check(key);
        java.time.Duration ttl = java.time.Duration.ofSeconds(Math.max(30, Math.min(ttlSeconds, 3600)));
        String name = filename == null || !filename.matches("[A-Za-z0-9._-]{1,120}") ? id + "-" + com.onevour.core.oniv.tenant.export.TenantExporter.file(exportId, part) : filename;
        java.net.URI url = exports().link(id, exportId, part, ttl, name).orElseThrow(() -> new NotSupportedException("export link"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("url", url.toString());
        body.put("expires_in", ttl.getSeconds());
        return body;
    }

    /** part ZIP dengan ukuran diketahui: Spring MVC melayani Range (206) dari resource ini */
    static final class ExportPartResource extends org.springframework.core.io.AbstractResource {
        private final com.onevour.core.oniv.tenant.export.TenantExportStorage storage;
        private final String key;
        private final long size;
        private final String filename;

        ExportPartResource(com.onevour.core.oniv.tenant.export.TenantExportStorage storage, String key, long size, String filename) {
            this.storage = storage;
            this.key = key;
            this.size = size;
            this.filename = filename;
        }

        @Override
        public InputStream getInputStream() throws IOException {
            return storage.open(key);
        }

        @Override
        public long contentLength() {
            return size;
        }

        @Override
        public String getFilename() {
            return filename;
        }

        @Override
        public boolean exists() {
            return true;
        }

        @Override
        public String getDescription() {
            return "ekspor " + key;
        }
    }

    @DeleteMapping("/tenants/{id}/exports/{exportId}")
    public ResponseEntity<Void> deleteExport(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                             @PathVariable("id") String id, @PathVariable("exportId") String exportId) throws IOException {
        guard.check(key);
        exports().delete(id, exportId);
        return ResponseEntity.noContent().build();
    }

    private TenantExportService exports() {
        if (exports == null) throw new NotSupportedException("export");
        return exports;
    }

    @PutMapping("/tenants/{id}/sites/{siteId}")
    public ResponseEntity<Void> updateSite(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                           @PathVariable("id") String id, @PathVariable("siteId") String siteId,
                                           @RequestBody ProvisionSiteRequest request) {
        guard.check(key);
        service.updateSite(id, siteId, request);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/tenants/{id}/sites/{siteId}/modules")
    public ResponseEntity<Void> siteModules(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                            @PathVariable("id") String id, @PathVariable("siteId") String siteId,
                                            @RequestBody ProvisionModulesRequest request) {
        guard.check(key);
        service.siteModules(id, siteId, request.getModules());
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/tenants/{id}/sites/{siteId}/limits")
    public ResponseEntity<Void> siteLimits(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                           @PathVariable("id") String id, @PathVariable("siteId") String siteId,
                                           @RequestBody Map<String, Object> limits) {
        guard.check(key);
        service.siteLimits(id, siteId, limits);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/tenants/{id}/sites/{siteId}/suspend")
    public ResponseEntity<Void> suspendSite(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                            @PathVariable("id") String id, @PathVariable("siteId") String siteId,
                                            @RequestBody(required = false) ProvisionSuspendRequest request) {
        guard.check(key);
        String mode = request == null || request.getMode() == null ? TenantProvisioningService.SUSPENDED : request.getMode();
        service.siteStatus(id, siteId, mode, request == null ? null : request.getReason());
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/tenants/{id}/sites/{siteId}/resume")
    public ResponseEntity<Void> resumeSite(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                           @PathVariable("id") String id, @PathVariable("siteId") String siteId) {
        guard.check(key);
        service.siteStatus(id, siteId, TenantProvisioningService.ACTIVE, null);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/tenants/{id}/users")
    public ProvisionUserResult createUser(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                          @PathVariable("id") String id, @RequestBody ProvisionUserRequest request) {
        guard.check(key);
        return service.createUser(id, request);
    }

    /** MOVE_USER (2.6.0): 200 {user_id}; 501 bila aplikasi belum mendukung (oniv menjalankan fallback) */
    @PostMapping("/tenants/{id}/users/{previousAccountId}/move")
    public ProvisionUserResult moveUser(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                        @PathVariable("id") String id, @PathVariable("previousAccountId") String previousAccountId,
                                        @RequestBody(required = false) ProvisionMoveUserRequest request) {
        guard.check(key);
        return service.moveUser(id, previousAccountId, request);
    }

    /** UPDATE_USER (2.6.0): 204; 501 bila aplikasi belum mendukung */
    @PutMapping("/tenants/{id}/users/{accountId}")
    public ResponseEntity<Void> updateUser(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                           @PathVariable("id") String id, @PathVariable("accountId") String accountId,
                                           @RequestBody(required = false) ProvisionUpdateUserRequest request) {
        guard.check(key);
        service.updateUser(id, accountId, request);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/tenants/{id}/users/{accountId}/deactivate")
    public ResponseEntity<Void> deactivateUser(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                               @PathVariable("id") String id, @PathVariable("accountId") String accountId,
                                               @RequestBody(required = false) byte[] body) {
        guard.check(key);
        service.userActive(id, accountId, siteId(body), false);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/tenants/{id}/users/{accountId}/activate")
    public ResponseEntity<Void> activateUser(@RequestHeader(value = ProvisioningKeyGuard.HEADER, required = false) String key,
                                             @PathVariable("id") String id, @PathVariable("accountId") String accountId,
                                               @RequestBody(required = false) byte[] body) {
        guard.check(key);
        service.userActive(id, accountId, siteId(body), true);
        return ResponseEntity.noContent().build();
    }

    /**
     * Dibaca sebagai byte, bukan objek: oniv lama mengirim POST tanpa body dengan Content-Type form, dan body bertipe
     * objek membuat Spring menolaknya 415. Body yang ada tapi rusak ditolak, supaya tidak berlaku di seluruh tenant.
     */
    private static String siteId(byte[] body) {
        if (body == null || new String(body, StandardCharsets.UTF_8).trim().isEmpty()) return null;
        try {
            ProvisionUserActiveRequest request = JSON.readValue(body, ProvisionUserActiveRequest.class);
            return request == null ? null : request.getSiteId();
        } catch (IOException e) {
            throw new TenantDatabaseException(400, "body bukan JSON yang valid", e);
        }
    }

    /** kesalahan provisioning dijawab dengan kodenya sendiri; pesan aman ditampilkan di oniv-account */
    @ExceptionHandler(TenantDatabaseException.class)
    public ResponseEntity<Map<String, Object>> failure(TenantDatabaseException e) {
        if (e.getStatus() >= 500 && e.getStatus() != 501) log.error("provisioning gagal: {}", e.getMessage(), e);
        else log.warn("provisioning ditolak {}: {}", e.getStatus(), e.getMessage());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", e.getStatus());
        if (e instanceof NotSupportedException) body.put("error", NotSupportedException.ERROR);
        if (e instanceof MoveTlsException) body.put("error", ((MoveTlsException) e).getError());
        body.put("message", e.getMessage());
        if (e instanceof OnlineMoveNotSuitableException) {
            FullCopyEstimate estimate = ((OnlineMoveNotSuitableException) e).getEstimate();
            body.put("error", OnlineMoveNotSuitableException.ERROR);
            java.util.List<Map<String, Object>> tables = new java.util.ArrayList<>();
            for (TenantRows.FullCopy each : estimate.getTables()) {
                Map<String, Object> table = new LinkedHashMap<>();
                table.put("table", each.getTable());
                table.put("reason", each.getReason());
                table.put("rows", each.getRows());
                table.put("over_limit", each.getRows() > estimate.getMaxRows());
                tables.add(table);
            }
            body.put("full_copy_tables", tables);
            body.put("full_copy_rows", estimate.getRows());
            body.put("cutover_estimate_seconds", estimate.getSeconds());
            body.put("full_copy_max_rows", estimate.getMaxRows());
            body.put("cutover_target_seconds", estimate.getTargetSeconds());
        }
        return ResponseEntity.status(e.getStatus()).body(body);
    }
}
