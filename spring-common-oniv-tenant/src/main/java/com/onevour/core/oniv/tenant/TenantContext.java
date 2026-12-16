package com.onevour.core.oniv.tenant;

import java.util.function.Supplier;

/**
 * Tenant request yang sedang berjalan (thread-local). Diisi filter / interceptor aplikasi setelah tenant diketahui
 * (header, token login), dan job latar lewat {@link #call}. Kosong = database utama.
 */
public final class TenantContext {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private TenantContext() {
    }

    public static String current() {
        return CURRENT.get();
    }

    public static void set(String tenantKey) {
        if (tenantKey == null) CURRENT.remove();
        else CURRENT.set(tenantKey);
    }

    public static void clear() {
        CURRENT.remove();
    }

    /** jalankan pekerjaan untuk satu tenant; tenant sebelumnya dipulihkan sesudahnya */
    public static <T> T call(String tenantKey, Supplier<T> work) {
        String previous = CURRENT.get();
        set(tenantKey);
        try {
            return work.get();
        } finally {
            set(previous);
        }
    }

    public static void run(String tenantKey, Runnable work) {
        call(tenantKey, () -> {
            work.run();
            return null;
        });
    }
}
