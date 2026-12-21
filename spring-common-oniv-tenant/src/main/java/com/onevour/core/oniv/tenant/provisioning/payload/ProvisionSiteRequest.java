package com.onevour.core.oniv.tenant.provisioning.payload;

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.Data;

/**
 * body tambah / ubah site. Field yang tidak dikenal library (mis. business_industry, data_start_date) diteruskan ke
 * hook lewat extras, sama seperti {@link ProvisionTenantRequest} (sejak 2.3.1).
 */
@Data
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public class ProvisionSiteRequest {

    private String tenantId;
    private String siteCode;
    private String name;
    private String siteName;
    private String businessType;
    private String timeZone;
    private String address;
    private String npwp;
    private String phone;

    private Map<String, Object> extras = new LinkedHashMap<>();

    @JsonAnySetter
    public void extra(String name, Object value) {
        extras.put(name, value);
    }

    @JsonAnyGetter
    public Map<String, Object> getExtras() {
        return extras;
    }
}
