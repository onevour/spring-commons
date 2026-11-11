package com.onevour.core.crypto.key;

import com.onevour.core.crypto.AESCryptoKeyLoader;
import com.onevour.core.crypto.AESKeys;
import com.onevour.core.crypto.vault.VaultTransitClient;

import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.security.spec.AlgorithmParameterSpec;
import java.util.Arrays;
import java.util.Objects;

/**
 * Kunci AES yang disimpan terbungkus Vault Transit ("vault:vN:..."). {@link #loadKey()} membuka bungkusnya lewat
 * {@link VaultTransitClient#decrypt(String)}; master key tetap di Vault, kunci AES hanya ada di memori.
 *
 * <pre>
 * String wrapped = AESKeyVaultLoader.newWrappedKey(vault, 256);   // simpan di config / DB
 * AESCrypto aes = new AESCrypto("AES/GCM/NoPadding", new AESKeyVaultLoader(vault, wrapped));
 * </pre>
 */
public class AESKeyVaultLoader extends AESCryptoKeyLoader {

    private final VaultTransitClient vault;
    private final String wrappedKey;
    private final byte[] context;
    private final AlgorithmParameterSpec algorithmParameterSpec;

    public AESKeyVaultLoader(VaultTransitClient vault, String wrappedKey) {
        this(vault, wrappedKey, null, null);
    }

    /**
     * @param context context transit (hanya key derived=true), boleh null
     * @param iv      hanya untuk CBC, boleh null
     */
    public AESKeyVaultLoader(VaultTransitClient vault, String wrappedKey, byte[] context, byte[] iv) {
        this.vault = Objects.requireNonNull(vault, "vault");
        if (!VaultTransitClient.isCiphertext(wrappedKey)) throw new IllegalArgumentException("kunci AES terbungkus bukan ciphertext Vault Transit");
        this.wrappedKey = wrappedKey;
        this.context = Objects.isNull(context) ? null : context.clone();
        this.algorithmParameterSpec = Objects.isNull(iv) ? null : new IvParameterSpec(iv.clone());
    }

    /** kunci AES acak baru yang langsung dibungkus Vault; hanya bentuk terbungkus yang dikembalikan */
    public static String newWrappedKey(VaultTransitClient vault, int bits) {
        byte[] key = AESKeys.newKey(bits);
        try {
            return vault.encrypt(key);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    public String wrappedKey() {
        return wrappedKey;
    }

    @Override
    public AlgorithmParameterSpec getAlgorithmParameterSpec() {
        return algorithmParameterSpec;
    }

    @Override
    public void loadKey() {
        byte[] key = vault.decrypt(wrappedKey, context);
        try {
            if (key.length != 16 && key.length != 24 && key.length != 32) {
                throw new IllegalArgumentException("kunci dari Vault bukan kunci AES (panjang " + key.length + " byte)");
            }
            secretKey = new SecretKeySpec(key, "AES");
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }
}
