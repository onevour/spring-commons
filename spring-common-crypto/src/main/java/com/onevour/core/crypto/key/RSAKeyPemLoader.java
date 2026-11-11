package com.onevour.core.crypto.key;

import com.onevour.core.crypto.RSACryptoKeyLoader;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Kunci RSA dari PEM (teks) atau file PEM/DER, tanpa BouncyCastle. Salah satu sisi boleh null (mis. hanya public key
 * untuk enkripsi/verifikasi).
 * <ul>
 *     <li>public: {@code BEGIN PUBLIC KEY} (X.509 SPKI), {@code BEGIN RSA PUBLIC KEY} (PKCS#1), {@code BEGIN CERTIFICATE}</li>
 *     <li>private: {@code BEGIN PRIVATE KEY} (PKCS#8), {@code BEGIN RSA PRIVATE KEY} (PKCS#1)</li>
 *     <li>file tanpa header PEM dibaca sebagai DER (X.509 untuk public, PKCS#8 untuk private)</li>
 * </ul>
 * PEM terenkripsi ({@code ENCRYPTED PRIVATE KEY}, {@code Proc-Type: 4,ENCRYPTED}) ditolak; pakai {@link RSAKeyPkcs12Loader}.
 */
public class RSAKeyPemLoader extends RSACryptoKeyLoader {

    private static final Pattern PEM = Pattern.compile("-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----", Pattern.DOTALL);
    /** AlgorithmIdentifier rsaEncryption (1.2.840.113549.1.1.1) + NULL */
    private static final byte[] RSA_ALG_ID = {0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00};

    private final byte[] publicSource;
    private final byte[] privateSource;

    /** @param publicPem PEM public key / sertifikat, boleh null; @param privatePem PEM private key, boleh null */
    public RSAKeyPemLoader(String publicPem, String privatePem) {
        this(bytes(publicPem), bytes(privatePem));
    }

    private RSAKeyPemLoader(byte[] publicSource, byte[] privateSource) {
        if (Objects.isNull(publicSource) && Objects.isNull(privateSource)) throw new IllegalArgumentException("public dan private key RSA keduanya kosong");
        this.publicSource = publicSource;
        this.privateSource = privateSource;
    }

    /** dari file PEM atau DER; salah satu path boleh null */
    public static RSAKeyPemLoader fromFiles(Path publicKeyFile, Path privateKeyFile) {
        return new RSAKeyPemLoader(read(publicKeyFile), read(privateKeyFile));
    }

    @Override
    public void loadKey() {
        PublicKey pub = Objects.isNull(publicSource) ? null : publicKey(publicSource);
        PrivateKey priv = Objects.isNull(privateSource) ? null : privateKey(privateSource);
        keyPair = new KeyPair(pub, priv);
    }

    /** public key dari PEM/DER (SPKI, PKCS#1, atau sertifikat X.509) */
    public static PublicKey publicKey(byte[] source) {
        try {
            Block b = block(source);
            if (Objects.isNull(b)) return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(source));
            switch (b.type) {
                case "PUBLIC KEY":
                    return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(b.der));
                case "RSA PUBLIC KEY":
                    return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(spki(b.der)));
                case "CERTIFICATE":
                    return CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(b.der)).getPublicKey();
                default:
                    throw new IllegalArgumentException("PEM " + b.type + " bukan public key RSA");
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("public key RSA tidak valid", e);
        }
    }

    /** private key dari PEM/DER (PKCS#8 atau PKCS#1) */
    public static PrivateKey privateKey(byte[] source) {
        try {
            Block b = block(source);
            if (Objects.isNull(b)) return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(source));
            switch (b.type) {
                case "PRIVATE KEY":
                    return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(b.der));
                case "RSA PRIVATE KEY":
                    return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pkcs8(b.der)));
                case "ENCRYPTED PRIVATE KEY":
                    throw new IllegalArgumentException("private key PEM terenkripsi tidak didukung; pakai PKCS#12 (RSAKeyPkcs12Loader)");
                default:
                    throw new IllegalArgumentException("PEM " + b.type + " bukan private key RSA");
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("private key RSA tidak valid", e);
        }
    }

    private static Block block(byte[] source) {
        String text = new String(source, StandardCharsets.US_ASCII);
        Matcher m = PEM.matcher(text);
        if (!m.find()) {
            if (text.contains("-----BEGIN")) throw new IllegalArgumentException("PEM tidak lengkap");
            return null;
        }
        String body = m.group(2);
        if (body.contains("Proc-Type:") || body.contains("DEK-Info:")) {
            throw new IllegalArgumentException("private key PEM terenkripsi tidak didukung; pakai PKCS#12 (RSAKeyPkcs12Loader)");
        }
        return new Block(m.group(1), Base64.getMimeDecoder().decode(body.replaceAll("\\s+", "")));
    }

    /** PKCS#1 RSAPrivateKey -> PKCS#8 PrivateKeyInfo */
    static byte[] pkcs8(byte[] pkcs1) {
        ByteArrayOutputStream inner = new ByteArrayOutputStream();
        inner.writeBytes(new byte[]{0x02, 0x01, 0x00}); // version 0
        inner.writeBytes(RSA_ALG_ID);
        tlv(inner, 0x04, pkcs1);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        tlv(out, 0x30, inner.toByteArray());
        return out.toByteArray();
    }

    /** PKCS#1 RSAPublicKey -> X.509 SubjectPublicKeyInfo */
    static byte[] spki(byte[] pkcs1) {
        byte[] bits = new byte[pkcs1.length + 1]; // byte pertama = jumlah bit tak terpakai (0)
        System.arraycopy(pkcs1, 0, bits, 1, pkcs1.length);
        ByteArrayOutputStream inner = new ByteArrayOutputStream();
        inner.writeBytes(RSA_ALG_ID);
        tlv(inner, 0x03, bits);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        tlv(out, 0x30, inner.toByteArray());
        return out.toByteArray();
    }

    private static void tlv(ByteArrayOutputStream out, int tag, byte[] value) {
        out.write(tag);
        int len = value.length;
        if (len < 0x80) {
            out.write(len);
        } else {
            int n = len > 0xffffff ? 4 : len > 0xffff ? 3 : len > 0xff ? 2 : 1;
            out.write(0x80 | n);
            for (int i = n - 1; i >= 0; i--) out.write((len >>> (8 * i)) & 0xff);
        }
        out.writeBytes(value);
    }

    private static byte[] bytes(String s) {
        return Objects.isNull(s) ? null : s.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] read(Path p) {
        if (Objects.isNull(p)) return null;
        try {
            return Files.readAllBytes(p);
        } catch (IOException e) {
            throw new IllegalArgumentException("file kunci RSA " + p + " tidak bisa dibaca", e);
        }
    }

    private static final class Block {
        final String type;
        final byte[] der;

        Block(String type, byte[] der) {
            this.type = type;
            this.der = der;
        }
    }
}
