package com.onevour.core.oniv.tenant.archive;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;

/**
 * AES-256-GCM per segmen 1 MiB, supaya file arsip sebesar apa pun bisa dienkripsi dan dibuka tanpa dimuat ke memori
 * (GCM biasa harus membaca seluruh ciphertext sebelum tag dicek). Format:
 * <pre>
 * "OGA1" | nonce prefix 8 byte | ( panjang 4 byte | ciphertext segmen + tag 16 byte )*
 * </pre>
 * Nonce segmen = prefix acak per file + nomor segmen 4 byte. AAD = nomor segmen + penanda segmen terakhir, sehingga
 * segmen yang ditukar, dibuang, atau file yang terpotong gagal dibuka.
 */
public final class SegmentedGcm {

    static final byte[] MAGIC = {'O', 'G', 'A', '1'};
    static final int SEGMENT = 1 << 20;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private SegmentedGcm() {
    }

    public static OutputStream encrypt(OutputStream out, byte[] key) throws IOException {
        return new Encrypting(out, key);
    }

    public static InputStream decrypt(InputStream in, byte[] key) throws IOException {
        return new Decrypting(in, key);
    }

    private static Cipher cipher(int mode, byte[] key, byte[] prefix, int segment, boolean last) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        byte[] nonce = ByteBuffer.allocate(12).put(prefix).putInt(segment).array();
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(ByteBuffer.allocate(5).putInt(segment).put((byte) (last ? 1 : 0)).array());
        return cipher;
    }

    private static final class Encrypting extends FilterOutputStream {
        private final byte[] key;
        private final byte[] prefix = new byte[8];
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(SEGMENT);
        private int segment;
        private boolean closed;

        Encrypting(OutputStream out, byte[] key) throws IOException {
            super(out);
            if (key == null || key.length != 32) throw new IllegalArgumentException("kunci arsip wajib 32 byte (AES-256)");
            this.key = key.clone();
            RANDOM.nextBytes(prefix);
            out.write(MAGIC);
            out.write(prefix);
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            while (len > 0) {
                int room = SEGMENT - buffer.size();
                if (room == 0) {
                    // ** segmen penuh baru ditulis saat ada data berikutnya: segmen terakhir selalu ditandai saat close
                    seal(false);
                    continue;
                }
                int n = Math.min(room, len);
                buffer.write(b, off, n);
                off += n;
                len -= n;
            }
        }

        private void seal(boolean last) throws IOException {
            try {
                byte[] sealed = cipher(Cipher.ENCRYPT_MODE, key, prefix, segment++, last).doFinal(buffer.toByteArray());
                out.write(ByteBuffer.allocate(4).putInt(sealed.length).array());
                out.write(sealed);
                buffer.reset();
            } catch (GeneralSecurityException e) {
                throw new IOException("enkripsi arsip gagal: " + e.getMessage(), e);
            }
        }

        @Override
        public void flush() throws IOException {
            out.flush();
        }

        @Override
        public void close() throws IOException {
            if (closed) return;
            closed = true;
            try {
                seal(true);
            } finally {
                out.close();
            }
        }
    }

    private static final class Decrypting extends InputStream {
        private final DataInputStream in;
        private final byte[] key;
        private final byte[] prefix = new byte[8];
        private byte[] next;
        private byte[] plain = new byte[0];
        private int position;
        private int segment;
        private boolean done;

        Decrypting(InputStream in, byte[] key) throws IOException {
            this.in = new DataInputStream(in);
            this.key = key.clone();
            byte[] magic = new byte[4];
            this.in.readFully(magic);
            if (!java.util.Arrays.equals(magic, MAGIC)) throw new IOException("bukan file arsip oniv (format tidak dikenal)");
            this.in.readFully(prefix);
            this.next = readSealed();
            if (next == null) throw new IOException("file arsip kosong / terpotong");
        }

        private byte[] readSealed() throws IOException {
            int length;
            try {
                length = in.readInt();
            } catch (EOFException e) {
                return null;
            }
            if (length < 16 || length > SEGMENT + 16) throw new IOException("segmen arsip rusak");
            byte[] sealed = new byte[length];
            in.readFully(sealed);
            return sealed;
        }

        private boolean fill() throws IOException {
            if (done) return false;
            byte[] current = next;
            next = readSealed();
            boolean last = next == null;
            try {
                plain = cipher(Cipher.DECRYPT_MODE, key, prefix, segment++, last).doFinal(current);
            } catch (GeneralSecurityException e) {
                throw new IOException("arsip rusak, terpotong, atau kunci salah", e);
            }
            position = 0;
            done = last;
            return true;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            while (position >= plain.length) {
                if (!fill()) return -1;
            }
            int n = Math.min(len, plain.length - position);
            System.arraycopy(plain, position, b, off, n);
            position += n;
            return n;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }
}
