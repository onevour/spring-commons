package com.onevour.core.oniv.tenant;

import java.util.function.Supplier;

/**
 * Tenant request yang sedang berjalan (thread-local). Diisi filter / interceptor aplikasi setelah tenant diketahui
 * (header, token login), dan job latar lewat {@link #call}. Kosong = database utama.
 * <p>
 * Aplikasi yang menaruh banyak tenant di satu database (HR) boleh memilih database langsung lewat
 * {@link #setDatabase} (kunci = reg_database.db_key registry), untuk pekerjaan per database: login yang mencari
 * identitas di semua database, job per database, salin katalog. Tenant key, bila diisi, lebih diutamakan.
 */
public final class TenantContext {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private static final ThreadLocal<String> DATABASE = new ThreadLocal<>();

    private static final ThreadLocal<Boolean> PROVISIONING = new ThreadLocal<>();

    private TenantContext() {
    }

    public static String current() {
        return CURRENT.get();
    }

    public static void set(String tenantKey) {
        if (tenantKey == null) CURRENT.remove();
        else CURRENT.set(tenantKey);
    }

    /** kunci database registry yang dipilih langsung; null = tidak ada */
    public static String currentDatabase() {
        return DATABASE.get();
    }

    public static void setDatabase(String dbKey) {
        if (dbKey == null) DATABASE.remove();
        else DATABASE.set(dbKey);
    }

    public static void clear() {
        CURRENT.remove();
        DATABASE.remove();
        PROVISIONING.remove();
    }

    /**
     * true selama perintah provisioning dari oniv berjalan ({@link #callProvisioning}): koneksi tenant READ_ONLY tetap
     * boleh menulis, karena oniv sendiri yang membuat tenant hanya-baca (mis. saat pindah kantor pusat) lalu meminta
     * aplikasi mengubah datanya
     */
    public static boolean isProvisioning() {
        return Boolean.TRUE.equals(PROVISIONING.get());
    }

    /** {@link #call} untuk perintah provisioning oniv: penulisan diizinkan walau tenant READ_ONLY */
    public static <T> T callProvisioning(String tenantKey, Supplier<T> work) {
        Boolean previous = PROVISIONING.get();
        PROVISIONING.set(Boolean.TRUE);
        try {
            return call(tenantKey, work);
        } finally {
            if (previous == null) PROVISIONING.remove();
            else PROVISIONING.set(previous);
        }
    }

    public static void runProvisioning(String tenantKey, Runnable work) {
        callProvisioning(tenantKey, () -> {
            work.run();
            return null;
        });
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

    /** jalankan pekerjaan di satu database (kunci registry); pilihan sebelumnya dipulihkan sesudahnya */
    public static <T> T callInDatabase(String dbKey, Supplier<T> work) {
        String previous = DATABASE.get();
        setDatabase(dbKey);
        try {
            return work.get();
        } finally {
            setDatabase(previous);
        }
    }
}
