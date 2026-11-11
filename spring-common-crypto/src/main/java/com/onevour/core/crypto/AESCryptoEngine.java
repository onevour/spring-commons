package com.onevour.core.crypto;


public interface AESCryptoEngine extends Crypto {

    /** enkripsi data biner; GCM: hasil = nonce(12) + ciphertext + tag(16) */
    default byte[] encrypt(byte[] plain) throws Exception {
        throw new UnsupportedOperationException("enkripsi byte[] belum didukung engine ini");
    }

    /** kebalikan {@link #encrypt(byte[])} */
    default byte[] decryptBytes(byte[] sealed) throws Exception {
        throw new UnsupportedOperationException("dekripsi byte[] belum didukung engine ini");
    }

    /** enkripsi dengan additional authenticated data (hanya GCM) */
    default byte[] encrypt(byte[] plain, byte[] aad) throws Exception {
        throw new UnsupportedOperationException("AAD hanya didukung mode GCM");
    }

    /** dekripsi dengan additional authenticated data (hanya GCM); AAD harus sama dengan saat enkripsi */
    default byte[] decrypt(byte[] sealed, byte[] aad) throws Exception {
        throw new UnsupportedOperationException("AAD hanya didukung mode GCM");
    }

}
