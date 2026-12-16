package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import java.util.LinkedHashMap;
import java.util.Map;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import lombok.Data;

/** body POST /tenants dari oniv-account; idempoten terhadap tenant_id. Field yang tidak dikenal library diteruskan ke hook lewat extras. */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionTenantRequest {

    /** id tenant global oniv-account */
    private String tenantId;
    private String companyName;
    private String siteName;
    private String businessType;
    private String npwp;
    private String address;
    private String phone;
    private Owner owner;
    /** SHARED / DEDICATED_SCHEMA / DEDICATED_DB */
    private String dbMode;
    /** {key, name, engine, host, port, tier}: node dari katalog oniv-account */
    private Map<String, Object> database;
    private String erpCompanyId;
    private String siteId;
    /** CID */
    private String companyCode;
    /** SID */
    private String siteCode;
    private String timeZone;

    private Map<String, Object> extras = new LinkedHashMap<>();

    @JsonAnySetter
    public void extra(String name, Object value) {
        extras.put(name, value);
    }

    @JsonAnyGetter
    public Map<String, Object> getExtras() {
        return extras;
    }

    @Data
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public static class Owner {
        private String username;
        private String name;
        private String email;
        private String phone;
        /** hash BCrypt dari oniv-account, bukan password */
        private String passwordHash;
        private String accountId;
    }
}
