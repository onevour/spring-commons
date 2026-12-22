package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.TenantDatabaseException;

/**
 * Endpoint baku yang tidak dipakai aplikasi ini: 404 dengan error NOT_IMPLEMENTED (keputusan 2026-12-18), supaya
 * oniv-account tahu fitur itu tidak ada di aplikasi ini (mis. UPDATE_SITE dilewati) tanpa mengira server rusak.
 */
public class NotSupportedException extends TenantDatabaseException {

    public static final String ERROR = "NOT_IMPLEMENTED";

    public NotSupportedException(String feature) {
        this(feature, 404);
    }

    /** @param status 404 (baku) atau 501 (rute 2.6.0 yang punya fallback di oniv-account: MOVE_USER, UPDATE_USER) */
    public NotSupportedException(String feature, int status) {
        super(status, feature + " not implemented di aplikasi ini");
    }
}
