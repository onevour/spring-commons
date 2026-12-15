package com.onevour.core.registry.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * hasil cari ULID oniv-account: scope TENANT (company) atau SITE
 */
@Data
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class RegistryTenantLookup {

    public static final String SCOPE_TENANT = "TENANT";

    public static final String SCOPE_SITE = "SITE";

    private String scope;

    private RegistrySite site;

    private RegistryTenant tenant;
}
