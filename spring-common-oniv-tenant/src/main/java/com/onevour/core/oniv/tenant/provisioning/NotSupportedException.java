package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.TenantDatabaseException;

/** Endpoint baku yang tidak dipakai aplikasi ini: 501, supaya oniv-account tahu fitur itu tidak ada. */
public class NotSupportedException extends TenantDatabaseException {

    public NotSupportedException(String feature) {
        super(501, feature + " tidak didukung aplikasi ini");
    }
}
