package com.onevour.core.crypto.key;

import com.onevour.core.crypto.AESCryptoKeyLoader;

import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.spec.AlgorithmParameterSpec;
import java.util.Objects;

/**
 * Kunci AES langsung dari byte (16/24/32 byte). Array disalin, jadi pemanggil boleh mengosongkan miliknya.
 * IV opsional, hanya untuk CBC; GCM membuat nonce acak sendiri.
 */
public class AESKeyBytesLoader extends AESCryptoKeyLoader {

    private final byte[] key;

    private final AlgorithmParameterSpec algorithmParameterSpec;

    public AESKeyBytesLoader(byte[] key) {
        this(key, null);
    }

    public AESKeyBytesLoader(byte[] key, byte[] iv) {
        Objects.requireNonNull(key, "key");
        if (key.length != 16 && key.length != 24 && key.length != 32) {
            throw new IllegalArgumentException("panjang kunci AES harus 16, 24 atau 32 byte, bukan " + key.length);
        }
        this.key = key.clone();
        this.algorithmParameterSpec = Objects.isNull(iv) ? null : new IvParameterSpec(iv.clone());
    }

    @Override
    public AlgorithmParameterSpec getAlgorithmParameterSpec() {
        return algorithmParameterSpec;
    }

    @Override
    public void loadKey() {
        secretKey = new SecretKeySpec(key, "AES");
    }
}
