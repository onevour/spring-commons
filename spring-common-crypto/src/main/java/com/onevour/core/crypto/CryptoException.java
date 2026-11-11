package com.onevour.core.crypto;

/**
 * Gagal enkripsi/dekripsi pada API byte[] (mis. tag GCM tidak cocok karena data diubah atau AAD salah).
 * Pesan tidak pernah berisi kunci maupun plaintext.
 */
public class CryptoException extends RuntimeException {

    public CryptoException(String message) {
        super(message);
    }

    public CryptoException(String message, Throwable cause) {
        super(message, cause);
    }
}
