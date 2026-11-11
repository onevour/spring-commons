package com.onevour.core.jpa.crypto;

import com.onevour.core.crypto.aes.AESCrypto;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/**
 * Satu kunci data untuk semua kolom (default, dari {@code spring-common.jpa.crypto.key}). Blind index memakai
 * HMAC-SHA256(kunci, "blind-index") sebagai kunci HMAC, sama dengan sds-absence FieldCrypto.
 */
public class SingleKeyFieldKeyResolver implements FieldKeyResolver, BlindIndexKeyProvider {

    private final FieldKey key;
    private final byte[] blindKey;

    public SingleKeyFieldKeyResolver(String keyId, byte[] key) {
        if (key == null || (key.length != 16 && key.length != 24 && key.length != 32)) {
            throw new IllegalArgumentException("kunci kolom harus 16/24/32 byte");
        }
        this.key = new FieldKey(keyId, AESCrypto.gcm(key.clone()));
        this.blindKey = deriveBlindIndexKey(key);
    }

    /** HMAC-SHA256(kunci, "blind-index") */
    public static byte[] deriveBlindIndexKey(byte[] key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal("blind-index".getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 tidak tersedia", e);
        }
    }

    @Override
    public FieldKey encryptionKey(FieldContext context) {
        return key;
    }

    @Override
    public FieldKey decryptionKey(String keyId, FieldContext context) {
        if (!key.id().equals(keyId)) throw new FieldEncryptException("id kunci kolom tidak dikenal: " + keyId);
        return key;
    }

    @Override
    public byte[] blindIndexKey(FieldContext context) {
        return Arrays.copyOf(blindKey, blindKey.length);
    }

    @Override
    public String toString() {
        return "SingleKeyFieldKeyResolver[" + key.id() + "]";
    }
}
