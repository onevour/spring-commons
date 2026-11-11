package com.onevour.core.crypto.key;

import com.onevour.core.crypto.RSACryptoKeyLoader;
import com.onevour.core.crypto.RSAKeys;
import com.onevour.core.crypto.vault.VaultTransitClient;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;

/**
 * Pasangan kunci RSA dengan private key yang disimpan terbungkus Vault Transit ("vault:vN:...", isi = PKCS#8 DER).
 * Public key tidak rahasia, jadi disimpan biasa (PEM, base64 DER, atau sertifikat). {@link #loadKey()} membuka private
 * key lewat {@link VaultTransitClient#decrypt(String)}; master key tetap di Vault. Pendamping {@link AESKeyVaultLoader}.
 *
 * <pre>
 * RSAKeyVaultLoader.WrappedKeyPair kp = RSAKeyVaultLoader.newWrappedKeyPair(vault, 3072);
 * // simpan kp.publicKeyPem() dan kp.wrappedPrivateKey()
 * RSACrypto rsa = RSACrypto.of(new RSAKeyVaultLoader(vault, kp.publicKeyPem(), kp.wrappedPrivateKey()));
 * </pre>
 */
public class RSAKeyVaultLoader extends RSACryptoKeyLoader {

    private final VaultTransitClient vault;
    private final String publicKey;
    private final String wrappedPrivateKey;
    private final byte[] context;

    /**
     * @param publicKey         PEM / base64 DER / sertifikat; boleh null (hanya dekripsi / tanda tangan)
     * @param wrappedPrivateKey private key PKCS#8 terbungkus Vault; boleh null (hanya enkripsi / verifikasi)
     */
    public RSAKeyVaultLoader(VaultTransitClient vault, String publicKey, String wrappedPrivateKey) {
        this(vault, publicKey, wrappedPrivateKey, null);
    }

    /** @param context context transit (hanya key derived=true), boleh null */
    public RSAKeyVaultLoader(VaultTransitClient vault, String publicKey, String wrappedPrivateKey, byte[] context) {
        this.vault = Objects.requireNonNull(vault, "vault");
        if (Objects.isNull(publicKey) && Objects.isNull(wrappedPrivateKey)) throw new IllegalArgumentException("public dan private key RSA keduanya kosong");
        if (Objects.nonNull(wrappedPrivateKey) && !VaultTransitClient.isCiphertext(wrappedPrivateKey)) {
            throw new IllegalArgumentException("private key RSA terbungkus bukan ciphertext Vault Transit");
        }
        this.publicKey = publicKey;
        this.wrappedPrivateKey = wrappedPrivateKey;
        this.context = Objects.isNull(context) ? null : context.clone();
    }

    /** pasangan kunci RSA baru; private key langsung dibungkus Vault dan tidak dikembalikan dalam bentuk terbuka */
    public static WrappedKeyPair newWrappedKeyPair(VaultTransitClient vault, int bits) {
        KeyPair kp = RSAKeys.newKeyPair(bits);
        byte[] der = kp.getPrivate().getEncoded();
        try {
            return new WrappedKeyPair(pem(kp.getPublic()), vault.encrypt(der));
        } finally {
            Arrays.fill(der, (byte) 0);
        }
    }

    /** bungkus private key yang sudah ada (mis. migrasi dari file PEM ke Vault) */
    public static String wrapPrivateKey(VaultTransitClient vault, PrivateKey privateKey) {
        if (!"RSA".equals(privateKey.getAlgorithm())) throw new IllegalArgumentException("bukan private key RSA");
        byte[] der = privateKey.getEncoded();
        try {
            return vault.encrypt(der);
        } finally {
            Arrays.fill(der, (byte) 0);
        }
    }

    @Override
    public void loadKey() {
        PublicKey pub = Objects.isNull(publicKey) ? null : RSAKeyPemLoader.publicKey(publicSource(publicKey));
        PrivateKey priv = null;
        if (Objects.nonNull(wrappedPrivateKey)) {
            byte[] der = vault.decrypt(wrappedPrivateKey, context);
            try {
                priv = RSAKeyPemLoader.privateKey(der);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("isi terbungkus Vault bukan private key RSA PKCS#8");
            } finally {
                Arrays.fill(der, (byte) 0);
            }
        }
        keyPair = new KeyPair(pub, priv);
    }

    // PEM apa adanya; selain itu base64 DER
    private static byte[] publicSource(String s) {
        if (s.contains("-----BEGIN")) return s.getBytes(StandardCharsets.US_ASCII);
        try {
            return Base64.getMimeDecoder().decode(s.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("public key RSA bukan PEM atau base64 DER", e);
        }
    }

    static String pem(PublicKey key) {
        return "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(key.getEncoded())
                + "\n-----END PUBLIC KEY-----\n";
    }

    /** hasil {@link #newWrappedKeyPair(VaultTransitClient, int)}: keduanya aman disimpan di config / DB */
    public static final class WrappedKeyPair {
        private final String publicKeyPem;
        private final String wrappedPrivateKey;

        WrappedKeyPair(String publicKeyPem, String wrappedPrivateKey) {
            this.publicKeyPem = publicKeyPem;
            this.wrappedPrivateKey = wrappedPrivateKey;
        }

        public String publicKeyPem() {
            return publicKeyPem;
        }

        public String wrappedPrivateKey() {
            return wrappedPrivateKey;
        }
    }
}
