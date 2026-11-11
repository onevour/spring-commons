package com.onevour.core.jpa.crypto;

/** Gagal enkripsi / dekripsi kolom. Pesan tidak pernah memuat nilai kolom maupun kunci. */
public class FieldEncryptException extends RuntimeException {

    public FieldEncryptException(String message) {
        super(message);
    }

    public FieldEncryptException(String message, Throwable cause) {
        super(message, cause);
    }
}
