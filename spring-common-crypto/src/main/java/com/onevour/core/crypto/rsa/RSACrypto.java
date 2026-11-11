package com.onevour.core.crypto.rsa;

import com.onevour.core.crypto.Crypto;
import com.onevour.core.crypto.CryptoException;
import com.onevour.core.crypto.CryptoKeyAdapter;
import com.onevour.core.crypto.RSACryptoEngine;
import com.onevour.core.crypto.RSACryptoKeyLoader;
import com.onevour.core.crypto.utils.CryptoUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.binary.Hex;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.Signature;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.security.interfaces.RSAKey;
import java.util.Base64;
import java.util.Objects;

@Slf4j
public class RSACrypto implements RSACryptoEngine, Crypto {

    /** transformasi OAEP; parameter SHA-256 + MGF1-SHA-256 selalu diberikan eksplisit (default JDK = MGF1-SHA-1) */
    public static final String OAEP = "RSA/ECB/OAEPPadding";

    private static final OAEPParameterSpec OAEP_SHA256 = new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);

    /** RSASSA-PSS SHA-256, MGF1-SHA-256, salt 32 byte */
    private static final PSSParameterSpec PSS_SHA256 = new PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1);

    private final String transformation;

    private final RSACryptoKeyLoader cryptoKeyAdapter;

    public RSACrypto(String transformation, RSACryptoKeyLoader cryptoKeyAdapter) throws Exception {
        this.transformation = transformation;
        this.cryptoKeyAdapter = cryptoKeyAdapter;
        cryptoKeyAdapter.loadKey();
    }

    /** RSACrypto untuk OAEP-SHA256 / PSS dari loader apa pun; tanpa checked exception */
    public static RSACrypto of(RSACryptoKeyLoader keyLoader) {
        try {
            return new RSACrypto(OAEP, keyLoader);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new CryptoException("inisialisasi RSA gagal", e);
        }
    }

    /**
     * enkripsi RSA-OAEP (SHA-256, MGF1-SHA-256) dengan public key; maks (ukuran kunci byte - 66) byte, mis. 190 byte
     * untuk RSA-2048. Untuk data besar, enkripsi kunci AES-nya saja.
     */
    public byte[] encryptOaep(byte[] plain) {
        Objects.requireNonNull(plain, "plain");
        Key key = requireKey(cryptoKeyAdapter.encryptKey(), "public");
        int max = maxOaepPlaintext();
        if (max > 0 && plain.length > max) {
            throw new CryptoException("data terlalu besar untuk RSA-OAEP: " + plain.length + " byte, maksimal " + max
                    + " byte untuk kunci ini; enkripsi data dengan AES lalu enkripsi kunci AES-nya dengan RSA");
        }
        try {
            Cipher cipher = Cipher.getInstance(OAEP);
            cipher.init(Cipher.ENCRYPT_MODE, key, OAEP_SHA256);
            return cipher.doFinal(plain);
        } catch (Exception e) {
            throw new CryptoException("enkripsi RSA-OAEP gagal", e);
        }
    }

    /** dekripsi hasil {@link #encryptOaep(byte[])} dengan private key; data diubah / kunci salah = CryptoException */
    public byte[] decryptOaep(byte[] sealed) {
        Objects.requireNonNull(sealed, "sealed");
        Key key = requireKey(cryptoKeyAdapter.decryptKey(), "private");
        try {
            Cipher cipher = Cipher.getInstance(OAEP);
            cipher.init(Cipher.DECRYPT_MODE, key, OAEP_SHA256);
            return cipher.doFinal(sealed);
        } catch (Exception e) {
            throw new CryptoException("dekripsi RSA-OAEP gagal", e);
        }
    }

    /** tanda tangan RSASSA-PSS (SHA-256) dengan private key */
    public byte[] sign(byte[] data) {
        Objects.requireNonNull(data, "data");
        Key key = requireKey(cryptoKeyAdapter.decryptKey(), "private");
        try {
            Signature sig = Signature.getInstance("RSASSA-PSS");
            sig.setParameter(PSS_SHA256);
            sig.initSign((java.security.PrivateKey) key);
            sig.update(data);
            return sig.sign();
        } catch (Exception e) {
            throw new CryptoException("tanda tangan RSA-PSS gagal", e);
        }
    }

    /** verifikasi tanda tangan {@link #sign(byte[])} dengan public key; false bila tidak cocok */
    public boolean verify(byte[] data, byte[] signature) {
        Objects.requireNonNull(data, "data");
        Objects.requireNonNull(signature, "signature");
        Key key = requireKey(cryptoKeyAdapter.encryptKey(), "public");
        try {
            Signature sig = Signature.getInstance("RSASSA-PSS");
            sig.setParameter(PSS_SHA256);
            sig.initVerify((java.security.PublicKey) key);
            sig.update(data);
            return sig.verify(signature);
        } catch (java.security.SignatureException e) {
            // tanda tangan rusak / panjang salah = tidak valid, bukan error
            return false;
        } catch (Exception e) {
            throw new CryptoException("verifikasi RSA-PSS gagal", e);
        }
    }

    /** batas plaintext OAEP-SHA256 = ukuran kunci byte - 2*32 - 2; 0 bila ukuran kunci tidak diketahui */
    public int maxOaepPlaintext() {
        Key key = Objects.nonNull(cryptoKeyAdapter.encryptKey()) ? cryptoKeyAdapter.encryptKey() : cryptoKeyAdapter.decryptKey();
        if (!(key instanceof RSAKey)) return 0;
        return (((RSAKey) key).getModulus().bitLength() + 7) / 8 - 2 * 32 - 2;
    }

    /** teks UTF-8 -> OAEP -> base64 */
    public String encryptOaepToBase64(String plainText) {
        Objects.requireNonNull(plainText, "plainText");
        return Base64.getEncoder().encodeToString(encryptOaep(plainText.getBytes(StandardCharsets.UTF_8)));
    }

    /** kebalikan {@link #encryptOaepToBase64(String)} */
    public String decryptOaepFromBase64(String base64) {
        Objects.requireNonNull(base64, "base64");
        return new String(decryptOaep(decodeBase64(base64)), StandardCharsets.UTF_8);
    }

    /** tanda tangan PSS atas teks UTF-8, hasil base64 */
    public String signToBase64(String text) {
        Objects.requireNonNull(text, "text");
        return Base64.getEncoder().encodeToString(sign(text.getBytes(StandardCharsets.UTF_8)));
    }

    /** verifikasi {@link #signToBase64(String)}; base64 rusak = false */
    public boolean verifyBase64(String text, String signatureBase64) {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(signatureBase64, "signatureBase64");
        byte[] sig;
        try {
            sig = Base64.getDecoder().decode(signatureBase64);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return verify(text.getBytes(StandardCharsets.UTF_8), sig);
    }

    private static byte[] decodeBase64(String s) {
        try {
            return Base64.getDecoder().decode(s);
        } catch (IllegalArgumentException e) {
            throw new CryptoException("ciphertext RSA bukan base64 yang valid", e);
        }
    }

    private static Key requireKey(Key key, String which) {
        if (Objects.isNull(key)) throw new IllegalStateException(which + " key RSA tidak dimuat");
        return key;
    }

    @Override
    public CryptoKeyAdapter keyAdapter() {
        return cryptoKeyAdapter;
    }

    @Override
    public byte[] encrypt(String plainText) throws Exception {
        byte[] messageToBytes = plainText.getBytes();
        Cipher cipher = Cipher.getInstance(transformation);
        cipher.init(Cipher.ENCRYPT_MODE, cryptoKeyAdapter.encryptKey());
        return cipher.doFinal(messageToBytes);
    }

    @Override
    public String encryptToBase64(String plainText) throws Exception {
        return Base64.getEncoder().encodeToString(encrypt(plainText));
    }

    @Override
    public byte[] encryptBlockCipher(String message) throws Exception {
        Cipher cipher = Cipher.getInstance(transformation);
        cipher.init(Cipher.ENCRYPT_MODE, cryptoKeyAdapter.encryptKey());
        byte[] bytes = message.getBytes(StandardCharsets.UTF_8);
        return CryptoUtils.blockCipher(cipher, bytes, Cipher.ENCRYPT_MODE, keySizeBytes(cryptoKeyAdapter.encryptKey()));
    }


    @Override
    public String encryptBlockCipherToBase64(String message) throws Exception {
        return Base64.getEncoder().encodeToString(encryptBlockCipher(message));
    }

    @Override
    public String encryptBlockCipherToString(String message) throws Exception {
        byte[] encrypted = encryptBlockCipher(message);
        char[] encryptedTransferable = Hex.encodeHex(encrypted);
        return new String(encryptedTransferable);
    }

    @Override
    public String decrypt(String encryptedData) throws Exception {
        return decrypt(Base64.getDecoder().decode(encryptedData));
    }

    @Override
    public String decrypt(byte[] encryptedData) throws Exception {
        Cipher cipher = Cipher.getInstance(transformation);
        cipher.init(Cipher.DECRYPT_MODE, cryptoKeyAdapter.decryptKey());
        byte[] decryptedMessage = cipher.doFinal(encryptedData);
        return new String(decryptedMessage, StandardCharsets.UTF_8);
    }

    @Override
    public String decryptBlockCipher(byte[] bts) throws Exception {
        Cipher cipher = Cipher.getInstance(transformation);
        cipher.init(Cipher.DECRYPT_MODE, cryptoKeyAdapter.decryptKey());
        byte[] decrypted = CryptoUtils.blockCipher(cipher, bts, Cipher.DECRYPT_MODE, keySizeBytes(cryptoKeyAdapter.decryptKey()));
        return new String(decrypted, StandardCharsets.UTF_8).trim();
    }

    /** ukuran kunci RSA dalam byte; fallback 128 (1024 bit) bila kunci bukan RSAKey */
    static int keySizeBytes(Key key) {
        if (key instanceof RSAKey) {
            return ((RSAKey) key).getModulus().bitLength() / 8;
        }
        return CryptoUtils.DEFAULT_KEY_SIZE_BYTES;
    }

    @Override
    public String decryptBlockCipherFromString(String messageEncrypted) throws Exception {
        byte[] bts = Hex.decodeHex(messageEncrypted.toCharArray());
        return decryptBlockCipher(bts);
    }

    @Override
    public String decryptBlockCipherFromBase64(String messageEncrypted) throws Exception {
        byte[] bts = Base64.getDecoder().decode(messageEncrypted);
        return decryptBlockCipher(bts);
    }

}