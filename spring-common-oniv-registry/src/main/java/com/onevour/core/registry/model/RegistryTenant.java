package com.onevour.core.registry.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * tenant satu aplikasi di registry beserta database tempatnya
 */
@Data
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class RegistryTenant {

    public static final String PROVISIONING = "PROVISIONING";

    public static final String ACTIVE = "ACTIVE";

    public static final String READ_ONLY = "READ_ONLY";

    public static final String SUSPENDED = "SUSPENDED";

    private String applicationCode;

    private String tenantKey;

    private String onivTenantId;

    private String companyId;

    private String siteId;

    private String companyName;

    private String loginCode;

    private String companyCode;

    /** SHARED / DEDICATED / ISOLATED */
    private String dbMode;

    /** PROVISIONING / ACTIVE / READ_ONLY / SUSPENDED */
    private String status;

    private String suspendReason;

    /** data khusus aplikasi (modules, limits, branch_uid, ...) */
    private Map<String, Object> attributes = new LinkedHashMap<>();

    private RegistryDatabase database;

    private RegistryMove move;

    /** epoch millis perubahan terakhir di registry */
    private Long modifiedDate;

    @JsonIgnore
    public boolean isMoving() {
        return Objects.nonNull(move) && RegistryMove.MOVING.equals(move.getStatus());
    }

    @JsonIgnore
    public long modifiedMillis() {
        return Objects.isNull(modifiedDate) ? 0L : modifiedDate;
    }
}
