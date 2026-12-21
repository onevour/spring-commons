package com.onevour.core.oniv.tenant.archive;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** enkripsi arsip per segmen: bisa dibuka utuh, gagal bila diubah / dipotong / kunci salah */
class SegmentedGcmTest {

    private static final byte[] KEY = new byte[32];

    static {
        new Random(7).nextBytes(KEY);
    }

    @Test
    void shouldRoundTripDataLargerThanOneSegment() throws IOException {
        // Arrange: 2,5 segmen
        byte[] plain = new byte[(int) (SegmentedGcm.SEGMENT * 2.5)];
        new Random(1).nextBytes(plain);

        // Act
        byte[] sealed = seal(plain);
        byte[] opened = open(sealed, KEY);

        // Assert
        assertThat(opened).isEqualTo(plain);
        assertThat(sealed.length).isGreaterThan(plain.length);
    }

    @Test
    void shouldRoundTripEmptyAndExactSegment() throws IOException {
        assertThat(open(seal(new byte[0]), KEY)).isEmpty();
        byte[] exact = new byte[SegmentedGcm.SEGMENT];
        Arrays.fill(exact, (byte) 3);
        assertThat(open(seal(exact), KEY)).isEqualTo(exact);
    }

    @Test
    void shouldRefuseTamperedTruncatedOrWrongKey() throws IOException {
        // Arrange
        byte[] plain = new byte[SegmentedGcm.SEGMENT + 10];
        byte[] sealed = seal(plain);
        byte[] tampered = sealed.clone();
        tampered[tampered.length / 2] ^= 1;
        // potong tepat setelah segmen pertama (tanda "terakhir" hilang)
        byte[] truncated = Arrays.copyOf(sealed, 4 + 8 + 4 + SegmentedGcm.SEGMENT + 16);
        byte[] wrong = KEY.clone();
        wrong[0] ^= 1;

        // Act + Assert
        assertThat(catchThrowable(() -> open(tampered, KEY))).isInstanceOf(IOException.class);
        assertThat(catchThrowable(() -> open(truncated, KEY))).isInstanceOf(IOException.class);
        assertThat(catchThrowable(() -> open(sealed, wrong))).isInstanceOf(IOException.class);
    }

    private static byte[] seal(byte[] plain) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (OutputStream sealed = SegmentedGcm.encrypt(out, KEY)) {
            sealed.write(plain);
        }
        return out.toByteArray();
    }

    private static byte[] open(byte[] sealed, byte[] key) throws IOException {
        try (InputStream in = SegmentedGcm.decrypt(new ByteArrayInputStream(sealed), key)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[7000];
            int n;
            while ((n = in.read(buffer)) >= 0) out.write(buffer, 0, n);
            return out.toByteArray();
        }
    }
}
