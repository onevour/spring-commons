package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.TenantDatabaseException;

/**
 * Endpoint baku yang tidak dipakai aplikasi ini: 404 dengan error NOT_IMPLEMENTED (keputusan 2026-12-18), supaya
 * oniv-account tahu fitur itu tidak ada di aplikasi ini (mis. UPDATE_SITE dilewati) tanpa mengira server rusak.
 */
public class NotSupportedException extends TenantDatabaseException {

    public static final String ERROR = "NOT_IMPLEMENTED";

    public NotSupportedException(String feature) {
        super(404, feature + " not implemented di aplikasi ini");
    }
}
