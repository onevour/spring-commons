package com.onevour.core.oniv.tenant;

import java.util.Locale;

/** Jenis node / mode database tenant, sama dengan katalog DB oniv-account dan reg_node.tier. */
public enum Tier {

    /** banyak company dalam satu database bersama node */
    SHARED,
    /** satu database per company, node boleh dipakai company lain */
    DEDICATED,
    /** node khusus satu company */
    ISOLATED;

    /** kosong = SHARED; nilai lain ditolak 422 */
    public static Tier parse(String value) {
        if (value == null || value.trim().isEmpty()) return SHARED;
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new TenantDatabaseException(422, "tier harus SHARED, DEDICATED atau ISOLATED, bukan " + value.trim());
        }
    }
}
