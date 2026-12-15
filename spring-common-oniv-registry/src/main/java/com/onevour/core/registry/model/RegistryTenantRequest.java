package com.onevour.core.registry.model;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * daftar / ubah tenant (PUT .../tenants/{tenant_key})
 */
@Data
@NoArgsConstructor
public class RegistryTenantRequest {

    private String onivTenantId;

    private String companyId;

    private String siteId;

    private String companyName;

    private String loginCode;

    private String companyCode;

    private String dbMode;

    private String dbKey;

    private String status;

    private String suspendReason;

    private Map<String, Object> attributes = new LinkedHashMap<>();

    /** isi dari tenant yang sudah ada, supaya PUT hanya mengubah field yang di-set setelahnya */
    public static RegistryTenantRequest from(RegistryTenant tenant) {
        RegistryTenantRequest request = new RegistryTenantRequest();
        request.setOnivTenantId(tenant.getOnivTenantId());
        request.setCompanyId(tenant.getCompanyId());
        request.setSiteId(tenant.getSiteId());
        request.setCompanyName(tenant.getCompanyName());
        request.setLoginCode(tenant.getLoginCode());
        request.setCompanyCode(tenant.getCompanyCode());
        request.setDbMode(tenant.getDbMode());
        request.setDbKey(tenant.getDatabase() == null ? null : tenant.getDatabase().getDbKey());
        request.setStatus(tenant.getStatus());
        request.setSuspendReason(tenant.getSuspendReason());
        request.setAttributes(new LinkedHashMap<>(tenant.getAttributes() == null ? new LinkedHashMap<>() : tenant.getAttributes()));
        return request;
    }
}
