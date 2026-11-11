package com.onevour.core.crypto;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

/** pembuat pasangan kunci RSA acak */
public final class RSAKeys {

    public static final int DEFAULT_BITS = 3072;

    private RSAKeys() {
    }

    /** pasangan kunci RSA 3072 bit */
    public static KeyPair newKeyPair() {
        return newKeyPair(DEFAULT_BITS);
    }

    /** pasangan kunci RSA; minimal 2048 bit */
    public static KeyPair newKeyPair(int bits) {
        if (bits < 2048) throw new IllegalArgumentException("ukuran kunci RSA minimal 2048 bit, bukan " + bits);
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(bits, new SecureRandom());
            return g.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new CryptoException("RSA tidak tersedia", e);
        }
    }
}
