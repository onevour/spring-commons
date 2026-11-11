package com.onevour.core.crypto.aes;

import com.onevour.core.crypto.AESCryptoEngine;
import com.onevour.core.crypto.Crypto;
import com.onevour.core.crypto.AESCryptoKeyLoader;
import com.onevour.core.crypto.CryptoException;
import com.onevour.core.crypto.CryptoKeyAdapter;
import com.onevour.core.crypto.key.AESKeyBytesLoader;

import java.util.Objects;

public class AESCrypto implements Crypto {

    private AESCryptoEngine engine;

    public AESCrypto(String transformation, AESCryptoKeyLoader keyAdapter) throws Exception {
        keyAdapter.loadKey();
        if (transformation.contains("CBC")) {
            engine = new AESCryptoEngineCBC(transformation, keyAdapter);
        }
        if (transformation.contains("GCM")) {
            engine = new AESCryptoEngineGCM(transformation, keyAdapter);
        }
        if (Objects.isNull(engine)) {
            throw new IllegalArgumentException("Unsupported mode " + transformation);
        }
    }

    @Override
    public CryptoKeyAdapter keyAdapter() {
        return engine.keyAdapter();
    }

    @Override
    public byte[] encrypt(String plainText) throws Exception {
        return engine.encrypt(plainText);
    }

    @Override
    public String encryptToBase64(String plainText) throws Exception {
        return engine.encryptToBase64(plainText);
    }

    @Override
    public String decrypt(String encryptedData) throws Exception {
        return engine.decrypt(encryptedData);
    }

    @Override
    public String decrypt(byte[] encryptedData) throws Exception {
        return engine.decrypt(encryptedData);
    }

    /** AES-GCM (128/192/256 sesuai panjang kunci) dari kunci mentah; tanpa checked exception */
    public static AESCrypto gcm(byte[] key) {
        try {
            return new AESCrypto("AES/GCM/NoPadding", new AESKeyBytesLoader(key));
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new CryptoException("inisialisasi AES-GCM gagal", e);
        }
    }

    /** enkripsi data biner; GCM: hasil = nonce(12) + ciphertext + tag(16) */
    public byte[] encrypt(byte[] plain) {
        try {
            return engine.encrypt(plain);
        } catch (Exception e) {
            throw wrap("enkripsi gagal", e);
        }
    }

    /** dekripsi data biner hasil {@link #encrypt(byte[])} */
    public byte[] decryptBytes(byte[] sealed) {
        try {
            return engine.decryptBytes(sealed);
        } catch (Exception e) {
            throw wrap("dekripsi gagal", e);
        }
    }

    /** enkripsi dengan AAD (hanya GCM; CBC melempar UnsupportedOperationException) */
    public byte[] encrypt(byte[] plain, byte[] aad) {
        try {
            return engine.encrypt(plain, aad);
        } catch (Exception e) {
            throw wrap("enkripsi gagal", e);
        }
    }

    /** dekripsi dengan AAD (hanya GCM); data diubah atau AAD salah = CryptoException */
    public byte[] decrypt(byte[] sealed, byte[] aad) {
        try {
            return engine.decrypt(sealed, aad);
        } catch (Exception e) {
            throw wrap("dekripsi gagal", e);
        }
    }

    private static RuntimeException wrap(String message, Exception e) {
        if (e instanceof UnsupportedOperationException || e instanceof CryptoException) return (RuntimeException) e;
        return new CryptoException(message, e);
    }

}
