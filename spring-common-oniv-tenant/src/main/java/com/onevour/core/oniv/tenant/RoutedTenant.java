package com.onevour.core.oniv.tenant;

import com.onevour.core.registry.model.RegistryMove;
import com.onevour.core.registry.model.RegistryTenant;

/** Tenant dari registry beserta lokasi databasenya. */
public final class RoutedTenant {

    public static final String ACTIVE = "ACTIVE";

    public static final String READ_ONLY = "READ_ONLY";

    private final RegistryTenant tenant;

    private final DatabasePlacement placement;

    public RoutedTenant(RegistryTenant tenant, DatabasePlacement placement) {
        this.tenant = tenant;
        this.placement = placement;
    }

    public RegistryTenant getTenant() {
        return tenant;
    }

    public String getTenantKey() {
        return tenant.getTenantKey();
    }

    /** null bila registry belum mencatat database tenant */
    public DatabasePlacement getPlacement() {
        return placement;
    }

    public boolean isActive() {
        return ACTIVE.equalsIgnoreCase(tenant.getStatus());
    }

    /** boleh dipakai request biasa: ACTIVE atau READ_ONLY (hanya baca) */
    public boolean isUsable() {
        return isActive() || READ_ONLY.equalsIgnoreCase(tenant.getStatus());
    }

    /** status langganan READ_ONLY (atau sedang pindah DB): koneksi yang tetap dibuka dibuat read-only */
    public boolean isReadOnly() {
        return READ_ONLY.equalsIgnoreCase(tenant.getStatus()) || isMoving();
    }

    /**
     * data tenant sedang dipindah ke database lain: tenant maintenance, tidak boleh dibaca maupun ditulis (request
     * aplikasi, job, listener, dan provisioning ditolak sampai pindah selesai)
     */
    public boolean isMoving() {
        RegistryMove move = tenant.getMove();
        return move != null && RegistryMove.MOVING.equalsIgnoreCase(move.getStatus());
    }
}
