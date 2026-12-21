package com.onevour.core.oniv.tenant.provisioning;

import java.util.Objects;

/**
 * File tenant di luar database (object storage / disk) yang ikut dihapus saat purge. {@code store} = nama storage versi
 * aplikasi (mis. "s3", "local"), {@code key} = kunci objek; keduanya hanya dibaca {@link TenantFileStore} aplikasi.
 */
public final class TenantFile {

    /** panjang maksimum kolom antrean */
    public static final int MAX_STORE = 32;
    public static final int MAX_KEY = 1024;

    private final String store;
    private final String key;

    public TenantFile(String store, String key) {
        if (store == null || store.trim().isEmpty() || store.length() > MAX_STORE) {
            throw new IllegalArgumentException("store file tenant wajib diisi, maksimal " + MAX_STORE + " karakter: " + store);
        }
        if (key == null || key.trim().isEmpty() || key.length() > MAX_KEY) {
            throw new IllegalArgumentException("key file tenant wajib diisi, maksimal " + MAX_KEY + " karakter");
        }
        this.store = store;
        this.key = key;
    }

    public String getStore() {
        return store;
    }

    public String getKey() {
        return key;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof TenantFile)) return false;
        TenantFile other = (TenantFile) o;
        return store.equals(other.store) && key.equals(other.key);
    }

    @Override
    public int hashCode() {
        return Objects.hash(store, key);
    }

    @Override
    public String toString() {
        return store + ":" + key;
    }
}
