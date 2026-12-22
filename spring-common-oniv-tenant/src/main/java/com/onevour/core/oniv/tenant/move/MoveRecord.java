package com.onevour.core.oniv.tenant.move;

import com.onevour.core.oniv.tenant.DatabasePlacement;
import com.onevour.core.oniv.tenant.Engine;
import com.onevour.core.oniv.tenant.Tier;
import lombok.Data;

/** Satu pindah DB: asal (pool key) dan alamat lengkap tujuan, karena registry hanya mencatat db_key. */
@Data
public class MoveRecord {

    private String tenantKey;
    private MoveStage stage;
    private String engine;
    private String sourceNode;
    private String sourceDatabase;
    private String sourceHost;
    private int sourcePort;
    private String sourceTier;
    private String targetNode;
    private String targetDatabase;
    private String targetHost;
    private int targetPort;
    private String targetTier;
    private String error;
    private long updatedAt;
    /** pindah online (2.6.0): tenant tetap ACTIVE selama salin, cutover diminta oniv */
    private boolean online;
    /** pindah online: salin keyset semua tabel selesai (tinggal kejar perubahan) */
    private boolean synced;
    private long rowsCopied;
    private int tablesDone;
    private int tablesTotal;
    /** perubahan di asal yang belum disalin ulang (change capture) */
    private long pendingChanges;
    /** putaran kejar perubahan */
    private long rounds;
    private long startedAt;
    /** saat cutover diminta (tenant maintenance); 0 = belum */
    private long cutoverAt;
    /** tabel yang disalin utuh saat cutover (tanpa primary key, newIds, syarat tenant bukan kolom langsung) */
    private int fullCopyTables;
    private long fullCopyRows;
    /** perkiraan lama salin utuh saat cutover (detik) */
    private long cutoverEstimateSeconds;
    /**
     * 2.6.1: semua koneksi pindah ke asal dan tujuan wajib TLS terverifikasi (body move tls_required, pindah lintas
     * data center); false = koneksi seperti 2.6.0
     */
    private boolean tlsRequired;

    public static MoveRecord start(String tenantKey, DatabasePlacement source, DatabasePlacement target, long now) {
        MoveRecord record = new MoveRecord();
        record.setTenantKey(tenantKey);
        record.setStage(MoveStage.READ_ONLY);
        record.setEngine(target.getEngine().name());
        record.setSourceNode(source.getSentKey());
        record.setSourceDatabase(source.getName());
        record.setSourceHost(source.getHost());
        record.setSourcePort(source.getPort());
        record.setSourceTier(source.getTier().name());
        record.setTargetNode(target.getSentKey());
        record.setTargetDatabase(target.getName());
        record.setTargetHost(target.getHost());
        record.setTargetPort(target.getPort());
        record.setTargetTier(target.getTier().name());
        record.setUpdatedAt(now);
        record.setStartedAt(now);
        return record;
    }

    /** pindah online: mulai dari SYNCING, registry belum MOVING */
    public static MoveRecord startOnline(String tenantKey, DatabasePlacement source, DatabasePlacement target, long now) {
        MoveRecord record = start(tenantKey, source, target, now);
        record.setStage(MoveStage.SYNCING);
        record.setOnline(true);
        return record;
    }

    public DatabasePlacement source() {
        return new DatabasePlacement(sourceNode, sourceDatabase, Engine.valueOf(engine), sourceHost, sourcePort, Tier.valueOf(sourceTier));
    }

    public DatabasePlacement target() {
        return new DatabasePlacement(targetNode, targetDatabase, Engine.valueOf(engine), targetHost, targetPort, Tier.valueOf(targetTier));
    }
}
