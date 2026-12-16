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
        return record;
    }

    public DatabasePlacement source() {
        return new DatabasePlacement(sourceNode, sourceDatabase, Engine.valueOf(engine), sourceHost, sourcePort, Tier.valueOf(sourceTier));
    }

    public DatabasePlacement target() {
        return new DatabasePlacement(targetNode, targetDatabase, Engine.valueOf(engine), targetHost, targetPort, Tier.valueOf(targetTier));
    }
}
