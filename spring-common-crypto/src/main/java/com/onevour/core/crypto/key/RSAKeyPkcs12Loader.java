package com.onevour.core.crypto.key;

import com.onevour.core.crypto.RSACryptoKeyLoader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.Key;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.util.Arrays;
import java.util.Collections;
import java.util.Objects;

/**
 * Kunci RSA dari keystore PKCS#12 (.p12 / .pfx): private key + public key dari sertifikatnya. Alias null = entri
 * private key pertama. Password kunci = password keystore bila tidak diberikan terpisah.
 */
public class RSAKeyPkcs12Loader extends RSACryptoKeyLoader {

    private final Path file;
    private final byte[] content;
    private final char[] storePassword;
    private final char[] keyPassword;
    private final String alias;

    public RSAKeyPkcs12Loader(Path file, char[] password, String alias) {
        this(Objects.requireNonNull(file, "file"), null, password, password, alias);
    }

    /** isi .p12 di memori (mis. dari secret manager) */
    public RSAKeyPkcs12Loader(byte[] content, char[] password, String alias) {
        this(null, Objects.requireNonNull(content, "content").clone(), password, password, alias);
    }

    public RSAKeyPkcs12Loader(Path file, char[] storePassword, char[] keyPassword, String alias) {
        this(Objects.requireNonNull(file, "file"), null, storePassword, keyPassword, alias);
    }

    private RSAKeyPkcs12Loader(Path file, byte[] content, char[] storePassword, char[] keyPassword, String alias) {
        this.file = file;
        this.content = content;
        this.storePassword = Objects.isNull(storePassword) ? null : storePassword.clone();
        this.keyPassword = Objects.isNull(keyPassword) ? null : keyPassword.clone();
        this.alias = alias;
    }

    @Override
    public void loadKey() {
        KeyStore ks;
        try (InputStream in = Objects.nonNull(file) ? Files.newInputStream(file) : new java.io.ByteArrayInputStream(content)) {
            ks = KeyStore.getInstance("PKCS12");
            ks.load(in, storePassword);
        } catch (IOException e) {
            // password salah juga muncul sebagai IOException
            throw new IllegalArgumentException("keystore PKCS#12 " + source() + " tidak bisa dibuka (file atau password salah)", e);
        } catch (Exception e) {
            throw new IllegalArgumentException("keystore PKCS#12 " + source() + " tidak valid", e);
        }
        try {
            String a = Objects.nonNull(alias) ? alias : firstKeyAlias(ks);
            if (Objects.isNull(a) || !ks.isKeyEntry(a)) throw new IllegalArgumentException("keystore PKCS#12 " + source() + " tanpa private key" + (Objects.nonNull(alias) ? " alias " + alias : ""));
            Key key = ks.getKey(a, keyPassword);
            if (!(key instanceof PrivateKey) || !"RSA".equals(key.getAlgorithm())) throw new IllegalArgumentException("entri " + a + " bukan private key RSA");
            Certificate cert = ks.getCertificate(a);
            keyPair = new KeyPair(Objects.isNull(cert) ? null : cert.getPublicKey(), (PrivateKey) key);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("private key di keystore PKCS#12 " + source() + " tidak bisa dibaca (password kunci salah?)", e);
        }
    }

    /** kosongkan salinan password di loader ini */
    public void clearPasswords() {
        if (Objects.nonNull(storePassword)) Arrays.fill(storePassword, '\0');
        if (Objects.nonNull(keyPassword)) Arrays.fill(keyPassword, '\0');
    }

    private static String firstKeyAlias(KeyStore ks) throws Exception {
        for (String a : Collections.list(ks.aliases())) if (ks.isKeyEntry(a)) return a;
        return null;
    }

    private String source() {
        return Objects.nonNull(file) ? file.toString() : "(memori)";
    }
}
