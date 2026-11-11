package com.onevour.core.jpa.crypto;

/**
 * SPI kunci kolom terenkripsi. Default: {@link SingleKeyFieldKeyResolver} (satu kunci dari
 * {@code spring-common.jpa.crypto.key}). Rotasi kunci: kembalikan kunci aktif di {@link #encryptionKey} dan tetap
 * layani id kunci lama di {@link #decryptionKey}; nilai lama ditulis ulang dengan kunci baru saat field berubah.
 */
public interface FieldKeyResolver {

    /** kunci untuk mengenkripsi nilai baru kolom ini */
    FieldKey encryptionKey(FieldContext context);

    /**
     * kunci dengan id dari header ciphertext. {@code context} berisi tabel.kolom dari header (entityClass/field null
     * pada jalur tanpa entity). Lempar exception bila id tidak dikenal.
     */
    FieldKey decryptionKey(String keyId, FieldContext context);
}
