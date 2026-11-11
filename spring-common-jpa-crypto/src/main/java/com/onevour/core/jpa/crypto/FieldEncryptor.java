package com.onevour.core.jpa.crypto;

import com.onevour.core.crypto.CryptoException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Mesin enkripsi kolom ({@code enc:v2:}), dipakai listener Hibernate dan entity yang di-enhance. Juga dipakai langsung
 * oleh jalur JDBC / native query ({@link #decryptUnchecked}, {@link #encrypt}, {@link #blindIndex}).
 *
 * <ul>
 *   <li>Nilai tanpa awalan {@code enc:} dianggap teks biasa lama dan dikembalikan apa adanya (dienkripsi saat field
 *   berubah).</li>
 *   <li>Format lama (mis. {@code enc:v1:}) dibaca lewat {@link LegacyFieldFormat}.</li>
 *   <li>Awalan {@code enc:} lain tanpa format yang menerimanya = error.</li>
 * </ul>
 */
public class FieldEncryptor {

    private final FieldKeyResolver keys;
    private final BlindIndexKeyProvider blindKeys;
    private final List<LegacyFieldFormat> legacy;
    private final boolean configured;

    private static final FieldKeyResolver NO_KEY = new FieldKeyResolver() {
        @Override
        public FieldKey encryptionKey(FieldContext context) {
            throw new FieldEncryptException("kunci enkripsi kolom belum dikonfigurasi (spring-common.jpa.crypto.key)");
        }

        @Override
        public FieldKey decryptionKey(String keyId, FieldContext context) {
            return encryptionKey(context);
        }
    };

    /** encryptor tanpa kunci: teks biasa tetap terbaca, enkripsi / dekripsi gagal dengan pesan jelas */
    public static FieldEncryptor unconfigured(List<LegacyFieldFormat> legacy) {
        return new FieldEncryptor(NO_KEY, null, legacy);
    }

    public FieldEncryptor(FieldKeyResolver keys, BlindIndexKeyProvider blindKeys, List<LegacyFieldFormat> legacy) {
        this.keys = Objects.requireNonNull(keys, "FieldKeyResolver");
        this.blindKeys = blindKeys;
        this.legacy = legacy == null ? Collections.emptyList() : new ArrayList<>(legacy);
        this.configured = keys != NO_KEY;
    }

    /** false bila tidak ada kunci (lihat {@link #unconfigured}) */
    public boolean configured() {
        return configured;
    }

    public FieldEncryptor(FieldKeyResolver keys) {
        this(keys, keys instanceof BlindIndexKeyProvider ? (BlindIndexKeyProvider) keys : null, null);
    }

    /** true bila nilai mentah adalah ciphertext (enc:v2 atau format lama yang terdaftar) */
    public boolean isEncrypted(String raw) {
        if (raw == null) return false;
        if (FieldCipherV2.matches(raw)) return true;
        for (LegacyFieldFormat f : legacy) if (f.accepts(raw)) return true;
        return false;
    }

    /** true bila nilai memakai format lama (bukan enc:v2) */
    public boolean isLegacy(String raw) {
        if (raw == null || FieldCipherV2.matches(raw)) return false;
        for (LegacyFieldFormat f : legacy) if (f.accepts(raw)) return true;
        return false;
    }

    /**
     * enkripsi ke enc:v2. {@code rowId} null = tidak terikat id baris. null tetap null.
     */
    public String encrypt(FieldContext context, String rowId, String plain) {
        if (plain == null) return null;
        FieldKey key = keys.encryptionKey(context);
        if (key == null) throw new FieldEncryptException("tidak ada kunci untuk " + context);
        byte[] header = FieldCipherV2.header(key.id(), context.context(), rowId);
        try {
            return FieldCipherV2.encode(header, key.crypto().encrypt(plain.getBytes(StandardCharsets.UTF_8), header));
        } catch (CryptoException e) {
            throw new FieldEncryptException("enkripsi gagal untuk " + context, e);
        }
    }

    /**
     * dekripsi dengan pemeriksaan konteks: header harus milik kolom {@code context}, dan bila terikat id baris, id
     * harus sama dengan {@code rowId}. Teks biasa lama dikembalikan apa adanya.
     */
    public String decrypt(FieldContext context, String rowId, String raw) {
        if (raw == null) return null;
        if (!FieldCipherV2.matches(raw)) return decryptLegacy(raw, context);
        FieldCipherV2 c = FieldCipherV2.parse(raw);
        if (!c.context.equals(context.context())) {
            throw new FieldEncryptException("ciphertext bukan milik kolom " + context + " (tertulis untuk " + c.context + ")");
        }
        if (c.rowId != null && !c.rowId.equals(rowId)) {
            throw new FieldEncryptException("ciphertext " + context + " terikat ke baris lain");
        }
        return open(c, context);
    }

    /**
     * dekripsi tanpa pemeriksaan kolom / baris (jalur JDBC yang tidak tahu asal nilai): hanya keaslian ciphertext
     * (AES-GCM dengan header sebagai AAD) yang dijamin. Teks biasa dikembalikan apa adanya.
     */
    public String decryptUnchecked(String raw) {
        if (raw == null) return null;
        if (!FieldCipherV2.matches(raw)) return decryptLegacy(raw, null);
        FieldCipherV2 c = FieldCipherV2.parse(raw);
        return open(c, FieldContext.of(c.context, ""));
    }

    private String open(FieldCipherV2 c, FieldContext context) {
        FieldKey key = keys.decryptionKey(c.keyId, context);
        if (key == null) throw new FieldEncryptException("kunci " + c.keyId + " tidak ada untuk " + context);
        try {
            return new String(key.crypto().decrypt(c.sealed, c.header), StandardCharsets.UTF_8);
        } catch (CryptoException e) {
            throw new FieldEncryptException("dekripsi gagal untuk " + context + " (kunci salah atau nilai diubah)", e);
        }
    }

    private String decryptLegacy(String raw, FieldContext context) {
        for (LegacyFieldFormat f : legacy) if (f.accepts(raw)) return f.decrypt(raw, context);
        if (raw.startsWith("enc:")) {
            throw new FieldEncryptException("format ciphertext tidak dikenal" + (context == null ? "" : " di " + context)
                    + "; daftarkan LegacyFieldFormat");
        }
        return raw;
    }

    /** blind index: HMAC-SHA256 hex dari plain.trim().toLowerCase(Locale.ROOT); null tetap null */
    public String blindIndex(FieldContext context, String plain) {
        if (plain == null) return null;
        if (blindKeys == null) throw new FieldEncryptException("BlindIndexKeyProvider tidak ada untuk " + context);
        byte[] key = blindKeys.blindIndexKey(context);
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] h = mac.doFinal(plain.trim().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(64);
            for (byte b : h) sb.append(Character.forDigit((b >> 4) & 0xf, 16)).append(Character.forDigit(b & 0xf, 16));
            return sb.toString();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 tidak tersedia", e);
        }
    }
}
