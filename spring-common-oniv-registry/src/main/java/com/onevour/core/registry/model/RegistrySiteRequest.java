package com.onevour.core.registry.model;

import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * daftar / ubah site tenant (PUT .../tenants/{tenant_key}/sites/{site_id})
 */
@Data
@NoArgsConstructor
public class RegistrySiteRequest {

    private String onivTenantId;

    private String siteCode;

    private Boolean main;

    private String status;

    private String suspendReason;
}
