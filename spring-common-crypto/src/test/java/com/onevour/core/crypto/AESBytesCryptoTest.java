package com.onevour.core.crypto;

import com.onevour.core.crypto.aes.AESCrypto;
import com.onevour.core.crypto.key.AESKeyBytesLoader;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/** API byte[] / AAD / kunci mentah (2.0.5); offline */
class AESBytesCryptoTest {

    static byte[] binary(int size) {
        byte[] b = new byte[size];
        new SecureRandom().nextBytes(b);
        b[0] = 0;
        b[1] = (byte) 0xFF;
        b[2] = (byte) 0xC3; // bukan UTF-8 yang sah: harus tetap utuh
        return b;
    }

    @Test
    void newKeySizesAndRandomness() {
        assertEquals(16, AESKeys.newKey(128).length);
        assertEquals(24, AESKeys.newKey(192).length);
        assertEquals(32, AESKeys.newKey(256).length);
        assertFalse(Arrays.equals(AESKeys.newKey(256), AESKeys.newKey(256)));
        assertThrows(IllegalArgumentException.class, () -> AESKeys.newKey(100));
    }

    @Test
    void bytesLoaderValidatesAndCopiesKey() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new AESKeyBytesLoader(new byte[10]));
        assertThrows(NullPointerException.class, () -> new AESKeyBytesLoader(null));
        byte[] key = AESKeys.newKey(256);
        byte[] copy = key.clone();
        AESCrypto aes = new AESCrypto("AES/GCM/NoPadding", new AESKeyBytesLoader(key));
        Arrays.fill(key, (byte) 0); // pemanggil mengosongkan kuncinya
        byte[] sealed = aes.encrypt(binary(64));
        assertDoesNotThrow(() -> AESCrypto.gcm(copy).decryptBytes(sealed));
    }

    @Test
    void gcmBinaryRoundTripIntact() {
        AESCrypto aes = AESCrypto.gcm(AESKeys.newKey(256));
        for (int size : new int[]{0, 1, 4096, 1_000_003}) {
            byte[] plain = binary(Math.max(size, 3));
            byte[] sealed = aes.encrypt(plain);
            assertEquals(plain.length + 12 + 16, sealed.length);
            assertArrayEquals(plain, aes.decryptBytes(sealed));
        }
        byte[] plain = binary(32);
        assertFalse(Arrays.equals(aes.encrypt(plain), aes.encrypt(plain)), "nonce acak");
    }

    @Test
    void gcmAadRoundTripAndWrongAadFails() {
        AESCrypto aes = AESCrypto.gcm(AESKeys.newKey(256));
        byte[] plain = binary(500);
        byte[] aad = "employee_file/a.pdf|S:7:v1".getBytes(StandardCharsets.UTF_8);
        byte[] sealed = aes.encrypt(plain, aad);
        assertArrayEquals(plain, aes.decrypt(sealed, aad));
        assertThrows(CryptoException.class, () -> aes.decrypt(sealed, "employee_file/b.pdf|S:7:v1".getBytes(StandardCharsets.UTF_8)));
        assertThrows(CryptoException.class, () -> aes.decryptBytes(sealed), "tanpa AAD");
        // tanpa AAD vs AAD kosong setara di GCM
        byte[] noAad = aes.encrypt(plain);
        assertArrayEquals(plain, aes.decrypt(noAad, new byte[0]));
    }

    @Test
    void tamperedSealedBytesFail() {
        AESCrypto aes = AESCrypto.gcm(AESKeys.newKey(256));
        byte[] aad = "ctx".getBytes(StandardCharsets.UTF_8);
        byte[] sealed = aes.encrypt(binary(100), aad);
        for (int pos : new int[]{0, 11, 12, 60, sealed.length - 1}) {
            byte[] t = sealed.clone();
            t[pos] ^= 1;
            assertThrows(CryptoException.class, () -> aes.decrypt(t, aad), "byte " + pos);
        }
        assertThrows(CryptoException.class, () -> aes.decrypt(Arrays.copyOf(sealed, 20), aad), "terpotong");
        assertThrows(CryptoException.class, () -> AESCrypto.gcm(AESKeys.newKey(256)).decrypt(sealed, aad), "kunci lain");
    }

    @Test
    void stringApiStillCompatibleWithBytesApi() throws Exception {
        AESCrypto aes = AESCrypto.gcm(AESKeys.newKey(128));
        String text = "halo é 日本";
        assertEquals(text, aes.decrypt(aes.encrypt(text.getBytes(StandardCharsets.UTF_8))));
        assertEquals(text, new String(aes.decryptBytes(aes.encrypt(text)), StandardCharsets.UTF_8));
    }

    @Test
    void cbcBytesRoundTripAndAadUnsupported() throws Exception {
        byte[] iv = new byte[16];
        new SecureRandom().nextBytes(iv);
        AESCrypto aes = new AESCrypto("AES/CBC/PKCS5Padding", new AESKeyBytesLoader(AESKeys.newKey(256), iv));
        byte[] plain = binary(77);
        assertArrayEquals(plain, aes.decryptBytes(aes.encrypt(plain)));
        assertThrows(UnsupportedOperationException.class, () -> aes.encrypt(plain, new byte[1]));
        assertThrows(UnsupportedOperationException.class, () -> aes.decrypt(plain, new byte[1]));
    }
}
