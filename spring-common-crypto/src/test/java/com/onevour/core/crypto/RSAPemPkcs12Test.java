package com.onevour.core.crypto;

import com.onevour.core.crypto.key.RSAKeyBase64Loader;
import com.onevour.core.crypto.key.RSAKeyPemLoader;
import com.onevour.core.crypto.key.RSAKeyPkcs12Loader;
import com.onevour.core.crypto.rsa.RSACrypto;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class RSAPemPkcs12Test {

    static KeyPair pair;
    static String publicPem;
    static String privatePem;

    @BeforeAll
    static void keys() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        pair = g.generateKeyPair();
        publicPem = pem("PUBLIC KEY", pair.getPublic().getEncoded());
        privatePem = pem("PRIVATE KEY", pair.getPrivate().getEncoded());
    }

    static String pem(String type, byte[] der) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(der) + "\n-----END " + type + "-----\n";
    }

    /** isi OCTET STRING PKCS#8 = PKCS#1 RSAPrivateKey (RSA-2048: header 4 + versi 3 + algId 15 + tag/len 4) */
    static byte[] pkcs1Private() {
        byte[] p8 = pair.getPrivate().getEncoded();
        assertEquals(0x04, p8[22]);
        return Arrays.copyOfRange(p8, 26, p8.length);
    }

    /** isi BIT STRING SPKI = PKCS#1 RSAPublicKey (header 4 + algId 15 + tag/len 4 + unused-bits 1) */
    static byte[] pkcs1Public() {
        byte[] spki = pair.getPublic().getEncoded();
        assertEquals(0x03, spki[19]);
        return Arrays.copyOfRange(spki, 24, spki.length);
    }

    static void assertSameKeys(RSACrypto rsa) {
        assertArrayEquals(pair.getPublic().getEncoded(), rsa.keyAdapter().encryptKey().getEncoded());
        assertArrayEquals(pair.getPrivate().getEncoded(), rsa.keyAdapter().decryptKey().getEncoded());
    }

    @Test
    void pemPkcs8AndX509() {
        RSACrypto rsa = RSACrypto.of(new RSAKeyPemLoader(publicPem, privatePem));
        assertSameKeys(rsa);
        byte[] sealed = rsa.encryptOaep("halo".getBytes(StandardCharsets.UTF_8));
        assertEquals("halo", new String(rsa.decryptOaep(sealed), StandardCharsets.UTF_8));
    }

    @Test
    void pemPkcs1() {
        RSACrypto rsa = RSACrypto.of(new RSAKeyPemLoader(pem("RSA PUBLIC KEY", pkcs1Public()), pem("RSA PRIVATE KEY", pkcs1Private())));
        assertSameKeys(rsa);
    }

    @Test
    void pemWithCrlfAndSurroundingText() {
        String messy = "kunci produksi\r\n" + privatePem.replace("\n", "\r\n") + "\r\n";
        assertSameKeys(RSACrypto.of(new RSAKeyPemLoader(publicPem, messy)));
    }

    @Test
    void pemAndDerFiles(@TempDir Path dir) throws Exception {
        Path pub = dir.resolve("pub.pem");
        Path priv = dir.resolve("priv.der");
        Files.write(pub, publicPem.getBytes(StandardCharsets.US_ASCII));
        Files.write(priv, pair.getPrivate().getEncoded());
        assertSameKeys(RSACrypto.of(RSAKeyPemLoader.fromFiles(pub, priv)));
        assertThrows(IllegalArgumentException.class, () -> RSAKeyPemLoader.fromFiles(dir.resolve("tidak-ada.pem"), null));
    }

    @Test
    void wrongOrEncryptedPemRejected() {
        assertThrows(IllegalArgumentException.class, () -> RSACrypto.of(new RSAKeyPemLoader(privatePem, null)));
        assertThrows(IllegalArgumentException.class, () -> RSACrypto.of(new RSAKeyPemLoader(null, pem("ENCRYPTED PRIVATE KEY", new byte[]{1, 2}))));
        assertThrows(IllegalArgumentException.class, () -> RSACrypto.of(new RSAKeyPemLoader(null, "-----BEGIN PRIVATE KEY-----\nAAAA")));
        assertThrows(IllegalArgumentException.class, () -> new RSAKeyPemLoader(null, null));
    }

    @Test
    void oaepIsSha256AndInteroperableWithJdk() throws Exception {
        RSACrypto rsa = RSACrypto.of(new RSAKeyPemLoader(publicPem, privatePem));
        byte[] sealed = rsa.encryptOaep(new byte[]{9, 8, 7});
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("RSA/ECB/OAEPPadding");
        c.init(javax.crypto.Cipher.DECRYPT_MODE, pair.getPrivate(), new javax.crypto.spec.OAEPParameterSpec("SHA-256", "MGF1",
                java.security.spec.MGF1ParameterSpec.SHA256, javax.crypto.spec.PSource.PSpecified.DEFAULT));
        assertArrayEquals(new byte[]{9, 8, 7}, c.doFinal(sealed));
        assertFalse(Arrays.equals(sealed, rsa.encryptOaep(new byte[]{9, 8, 7})), "OAEP acak");
        assertEquals(256, sealed.length);
    }

    @Test
    void oaepLimitsTamperAndMissingKey() {
        RSACrypto rsa = RSACrypto.of(new RSAKeyPemLoader(publicPem, privatePem));
        assertNotNull(rsa.encryptOaep(new byte[190]));
        assertThrows(CryptoException.class, () -> rsa.encryptOaep(new byte[191]));
        byte[] sealed = rsa.encryptOaep(new byte[]{1});
        sealed[10] ^= 1;
        assertThrows(CryptoException.class, () -> rsa.decryptOaep(sealed));
        RSACrypto pubOnly = RSACrypto.of(new RSAKeyPemLoader(publicPem, null));
        assertThrows(IllegalStateException.class, () -> pubOnly.decryptOaep(new byte[256]));
        assertThrows(IllegalStateException.class, () -> pubOnly.sign(new byte[]{1}));
    }

    @Test
    void stringHelpersAndSizeMessage() {
        RSACrypto rsa = RSACrypto.of(new RSAKeyPemLoader(publicPem, privatePem));
        assertEquals(190, rsa.maxOaepPlaintext());
        String c = rsa.encryptOaepToBase64("NIK 3201 – rahasia");
        assertEquals("NIK 3201 – rahasia", rsa.decryptOaepFromBase64(c));
        assertThrows(CryptoException.class, () -> rsa.decryptOaepFromBase64("%%%"));
        CryptoException e = assertThrows(CryptoException.class, () -> rsa.encryptOaep(new byte[191]));
        assertTrue(e.getMessage().contains("maksimal 190"));
        String sig = rsa.signToBase64("halo");
        assertTrue(rsa.verifyBase64("halo", sig));
        assertFalse(rsa.verifyBase64("halo!", sig));
        assertFalse(rsa.verifyBase64("halo", "bukan base64%"));
    }

    @Test
    void newKeyPairDefault3072() {
        KeyPair kp = RSAKeys.newKeyPair();
        assertEquals(3072, ((java.security.interfaces.RSAKey) kp.getPublic()).getModulus().bitLength());
        RSACrypto rsa = RSACrypto.of(new RSAKeyBase64Loader(Base64.getEncoder().encodeToString(kp.getPublic().getEncoded()),
                Base64.getEncoder().encodeToString(kp.getPrivate().getEncoded())));
        assertEquals(318, rsa.maxOaepPlaintext());
        assertArrayEquals(new byte[318], rsa.decryptOaep(rsa.encryptOaep(new byte[318])));
        assertThrows(IllegalArgumentException.class, () -> RSAKeys.newKeyPair(1024));
    }

    @Test
    void wrongKeyFails() {
        RSACrypto a = RSACrypto.of(new RSAKeyPemLoader(publicPem, privatePem));
        KeyPair other = RSAKeys.newKeyPair(2048);
        RSACrypto b = RSACrypto.of(new RSAKeyPemLoader(pem("PUBLIC KEY", other.getPublic().getEncoded()), pem("PRIVATE KEY", other.getPrivate().getEncoded())));
        assertThrows(CryptoException.class, () -> b.decryptOaep(a.encryptOaep(new byte[]{1})));
        assertFalse(b.verify(new byte[]{1}, a.sign(new byte[]{1})));
    }

    @Test
    void pssSignVerify() {
        RSACrypto signer = RSACrypto.of(new RSAKeyBase64Loader(null, Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded())));
        RSACrypto verifier = RSACrypto.of(new RSAKeyPemLoader(publicPem, null));
        byte[] data = "slip gaji 2026-11".getBytes(StandardCharsets.UTF_8);
        byte[] sig = signer.sign(data);
        assertTrue(verifier.verify(data, sig));
        assertFalse(verifier.verify("slip gaji 2026-12".getBytes(StandardCharsets.UTF_8), sig));
        byte[] bad = sig.clone();
        bad[0] ^= 1;
        assertFalse(verifier.verify(data, bad));
        assertFalse(verifier.verify(data, new byte[3]));
        assertFalse(Arrays.equals(sig, signer.sign(data)), "PSS memakai salt acak");
    }

    @Test
    void pkcs12(@TempDir Path dir) throws Exception {
        Path p12 = dir.resolve("hr.p12");
        Path keytool = Paths.get(System.getProperty("java.home"), "bin", "keytool");
        Process p = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "hr", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=test", "-validity", "2", "-storetype", "PKCS12", "-keystore", p12.toString(),
                "-storepass", "rahasia1", "-keypass", "rahasia1").redirectErrorStream(true).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue(), new String(p.getInputStream().readAllBytes()));

        RSACrypto byAlias = RSACrypto.of(new RSAKeyPkcs12Loader(p12, "rahasia1".toCharArray(), "hr"));
        RSACrypto firstKey = RSACrypto.of(new RSAKeyPkcs12Loader(Files.readAllBytes(p12), "rahasia1".toCharArray(), null));
        byte[] sig = byAlias.sign(new byte[]{1, 2});
        assertTrue(firstKey.verify(new byte[]{1, 2}, sig));
        assertArrayEquals(new byte[]{5}, firstKey.decryptOaep(byAlias.encryptOaep(new byte[]{5})));

        assertThrows(IllegalArgumentException.class, () -> RSACrypto.of(new RSAKeyPkcs12Loader(p12, "salah".toCharArray(), "hr")));
        assertThrows(IllegalArgumentException.class, () -> RSACrypto.of(new RSAKeyPkcs12Loader(p12, "rahasia1".toCharArray(), "lain")));
    }
}
