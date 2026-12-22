package com.onevour.core.oniv.tenant.provisioning.payload;

import java.util.Map;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/** body POST /tenants/{id}/move: database tujuan */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionMoveRequest {

    private Map<String, Object> database;

    /**
     * true = pindah online (2.6.0): tenant tetap ACTIVE selama salin, registry belum MOVING; oniv memanggil
     * POST move/cutover setelah status READY. null / false = pindah biasa (registry MOVING dulu)
     */
    private Boolean online;

    public boolean isOnlineMove() {
        return Boolean.TRUE.equals(online);
    }
}
