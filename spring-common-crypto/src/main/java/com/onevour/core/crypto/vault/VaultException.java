package com.onevour.core.crypto.vault;

import com.onevour.core.crypto.CryptoException;

/**
 * Panggilan Vault gagal: tidak bisa dihubungi, HTTP error, atau balasan tidak lengkap. {@link #status()} = kode HTTP,
 * 0 bila tidak ada balasan. Pesan hanya memuat pesan error Vault, tidak pernah kunci, token, atau plaintext.
 */
public class VaultException extends CryptoException {

    private final int status;

    public VaultException(String message, int status) {
        super(message);
        this.status = status;
    }

    public VaultException(String message, Throwable cause) {
        super(message, cause);
        this.status = 0;
    }

    public int status() {
        return status;
    }
}
