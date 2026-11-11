package com.onevour.core.jpa.crypto;

/**
 * Hook baca format ciphertext lama (mis. sds-absence {@code enc:v1:}). Nilai lama hanya dibaca; saat field diubah
 * nilainya ditulis ulang dalam format {@code enc:v2:}. Daftarkan sebagai bean Spring.
 */
public interface LegacyFieldFormat {

    /** true bila nilai mentah kolom memakai format ini */
    boolean accepts(String raw);

    /** dekripsi nilai lama; {@code context} null pada jalur tanpa entity */
    String decrypt(String raw, FieldContext context);
}
