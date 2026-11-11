package com.onevour.core.jpa.crypto;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

/**
 * Format {@code enc:v2:} + base64(header || nonce(12) || ciphertext || tag(16)).
 *
 * <pre>
 * header = format(1) = 2
 *        | flags(1)            bit 0 = terikat id baris
 *        | len(1) | key id     (UTF-8, id kunci, bukan rahasia)
 *        | len(1) | konteks    (UTF-8, "tabel.kolom")
 *        | len(1) | id baris   (UTF-8, hanya bila bit 0)
 * </pre>
 *
 * Seluruh header adalah AAD AES-GCM: mengubah id kunci, konteks, id baris atau flag membuat dekripsi gagal.
 */
final class FieldCipherV2 {

    static final String PREFIX = "enc:v2:";
    static final byte FORMAT = 2;
    static final int FLAG_ROW = 1;

    final String keyId;
    final String context;
    /** null = tidak terikat id baris */
    final String rowId;
    final byte[] header;
    final byte[] sealed;

    private FieldCipherV2(String keyId, String context, String rowId, byte[] header, byte[] sealed) {
        this.keyId = keyId;
        this.context = context;
        this.rowId = rowId;
        this.header = header;
        this.sealed = sealed;
    }

    static boolean matches(String raw) {
        return raw != null && raw.startsWith(PREFIX);
    }

    static byte[] header(String keyId, String context, String rowId) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        out.write(FORMAT);
        out.write(rowId == null ? 0 : FLAG_ROW);
        field(out, keyId, "id kunci");
        field(out, context, "konteks");
        if (rowId != null) field(out, rowId, "id baris");
        return out.toByteArray();
    }

    private static void field(ByteArrayOutputStream out, String value, String what) {
        byte[] b = value.getBytes(StandardCharsets.UTF_8);
        if (b.length == 0 || b.length > 255) throw new FieldEncryptException(what + " harus 1-255 byte");
        out.write(b.length);
        out.write(b, 0, b.length);
    }

    static String encode(byte[] header, byte[] sealed) {
        byte[] all = Arrays.copyOf(header, header.length + sealed.length);
        System.arraycopy(sealed, 0, all, header.length, sealed.length);
        return PREFIX + Base64.getEncoder().encodeToString(all);
    }

    static FieldCipherV2 parse(String raw) {
        byte[] all;
        try {
            all = Base64.getDecoder().decode(raw.substring(PREFIX.length()));
        } catch (IllegalArgumentException e) {
            throw new FieldEncryptException("ciphertext enc:v2 rusak (base64)");
        }
        try {
            int p = 0;
            if (all[p++] != FORMAT) throw new FieldEncryptException("versi header enc:v2 tidak dikenal");
            int flags = all[p++] & 0xff;
            if ((flags & ~FLAG_ROW) != 0) throw new FieldEncryptException("flag header enc:v2 tidak dikenal");
            int n = all[p++] & 0xff;
            String keyId = new String(all, p, n, StandardCharsets.UTF_8);
            p += n;
            n = all[p++] & 0xff;
            String context = new String(all, p, n, StandardCharsets.UTF_8);
            p += n;
            String rowId = null;
            if ((flags & FLAG_ROW) != 0) {
                n = all[p++] & 0xff;
                rowId = new String(all, p, n, StandardCharsets.UTF_8);
                p += n;
            }
            if (all.length - p < 12 + 16) throw new FieldEncryptException("ciphertext enc:v2 terlalu pendek");
            return new FieldCipherV2(keyId, context, rowId, Arrays.copyOfRange(all, 0, p), Arrays.copyOfRange(all, p, all.length));
        } catch (ArrayIndexOutOfBoundsException | StringIndexOutOfBoundsException e) {
            throw new FieldEncryptException("header enc:v2 rusak");
        }
    }
}
