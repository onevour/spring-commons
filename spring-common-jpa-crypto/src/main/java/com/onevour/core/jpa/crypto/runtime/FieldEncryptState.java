package com.onevour.core.jpa.crypto.runtime;

import java.util.HashMap;
import java.util.Map;

/**
 * Status per entity (field transient {@code $$_fe_state} hasil enhancement): per field nilai ciphertext yang
 * tersimpan, cache plaintext-nya, dan nilai terakhir yang ditulis kode aplikasi. Diakses di bawah lock objek ini.
 * {@link #toString()} tidak pernah menampilkan nilai.
 */
public final class FieldEncryptState {

    static final class Slot {
        /** nilai mentah yang sama dengan kolom database (hasil load / flush terakhir) */
        String stored;
        /** plaintext dari {@link #stored}, valid bila {@link #decrypted} */
        String plain;
        boolean decrypted;
        /** referensi nilai terakhir yang di-set kode aplikasi (selalu plaintext) */
        String written;

        void reset(String raw) {
            stored = raw;
            plain = null;
            decrypted = false;
            written = null;
        }

        void cache(String cipher, String value) {
            stored = cipher;
            plain = value;
            decrypted = true;
            written = null;
        }
    }

    private final Map<String, Slot> slots = new HashMap<>(4);
    /** engine session factory yang terakhir memuat / menyimpan entity ini */
    volatile FieldEncryptEngine engine;

    Slot slot(String field) {
        return slots.computeIfAbsent(field, k -> new Slot());
    }

    @Override
    public String toString() {
        return "FieldEncryptState" + slots.keySet();
    }
}
