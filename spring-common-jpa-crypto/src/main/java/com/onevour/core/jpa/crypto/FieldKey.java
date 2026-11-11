package com.onevour.core.jpa.crypto;

import com.onevour.core.crypto.aes.AESCrypto;

import java.util.Objects;

/** Kunci data satu kolom: id kunci (masuk header ciphertext, bukan rahasia) + mesin AES-GCM. Isi kunci tidak terbuka. */
public final class FieldKey {

    private final String id;
    private final AESCrypto crypto;

    public FieldKey(String id, AESCrypto crypto) {
        if (id == null || id.isEmpty() || id.length() > 64) throw new IllegalArgumentException("id kunci 1-64 karakter");
        this.id = id;
        this.crypto = Objects.requireNonNull(crypto, "crypto");
    }

    public String id() {
        return id;
    }

    public AESCrypto crypto() {
        return crypto;
    }

    @Override
    public String toString() {
        return "FieldKey[" + id + "]";
    }
}
