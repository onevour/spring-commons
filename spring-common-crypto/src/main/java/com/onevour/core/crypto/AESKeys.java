package com.onevour.core.crypto;

import java.security.SecureRandom;

/** pembuat kunci AES acak (SecureRandom) */
public final class AESKeys {

    private static final SecureRandom RANDOM = new SecureRandom();

    private AESKeys() {
    }

    /** kunci acak 128, 192 atau 256 bit */
    public static byte[] newKey(int bits) {
        if (bits != 128 && bits != 192 && bits != 256) {
            throw new IllegalArgumentException("ukuran kunci AES harus 128, 192 atau 256 bit, bukan " + bits);
        }
        byte[] key = new byte[bits / 8];
        RANDOM.nextBytes(key);
        return key;
    }
}
