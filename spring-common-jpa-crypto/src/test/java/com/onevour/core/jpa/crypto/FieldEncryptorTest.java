package com.onevour.core.jpa.crypto;

import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FieldEncryptorTest {

    static final byte[] KEY = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
    final FieldEncryptor enc = new FieldEncryptor(new SingleKeyFieldKeyResolver("k1", KEY));
    final FieldContext nik = new FieldContext(null, "nik", "hr_employee", "nik_ktp", "");
    final FieldContext npwp = new FieldContext(null, "npwp", "hr_employee", "npwp", "");

    @Test
    void roundTripWithRandomNonce() {
        String a = enc.encrypt(nik, "7", "3201");
        String b = enc.encrypt(nik, "7", "3201");
        assertThat(a).startsWith("enc:v2:").isNotEqualTo(b);
        assertThat(enc.decrypt(nik, "7", a)).isEqualTo("3201");
        assertThat(enc.decryptUnchecked(a)).isEqualTo("3201");
        assertThat(enc.encrypt(nik, null, null)).isNull();
        assertThat(enc.decrypt(nik, null, null)).isNull();
        assertThat(enc.decrypt(nik, null, enc.encrypt(nik, null, ""))).isEmpty();
    }

    @Test
    void contextAndRowAreChecked() {
        String c = enc.encrypt(nik, "7", "3201");
        assertThatThrownBy(() -> enc.decrypt(npwp, "7", c)).isInstanceOf(FieldEncryptException.class);
        assertThatThrownBy(() -> enc.decrypt(nik, "8", c)).isInstanceOf(FieldEncryptException.class);
        String unbound = enc.encrypt(nik, null, "3201");
        assertThat(enc.decrypt(nik, "99", unbound)).isEqualTo("3201");
    }

    @Test
    void wrongKeyFailsWithoutLeakingValue() {
        String c = enc.encrypt(nik, null, "rahasia-sekali");
        byte[] other = KEY.clone();
        other[0] ^= 1;
        FieldEncryptor wrong = new FieldEncryptor(new SingleKeyFieldKeyResolver("k1", other));
        assertThatThrownBy(() -> wrong.decrypt(nik, null, c)).isInstanceOf(FieldEncryptException.class)
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("rahasia"));
        FieldEncryptor otherId = new FieldEncryptor(new SingleKeyFieldKeyResolver("k2", KEY));
        assertThatThrownBy(() -> otherId.decrypt(nik, null, c)).hasMessageContaining("k1");
    }

    @Test
    void plaintextPassesAndUnknownPrefixFails() {
        assertThat(enc.decrypt(nik, null, "3201")).isEqualTo("3201");
        assertThat(enc.isEncrypted("3201")).isFalse();
        assertThatThrownBy(() -> enc.decryptUnchecked("enc:v1:abc")).isInstanceOf(FieldEncryptException.class);
        assertThatThrownBy(() -> enc.decryptUnchecked("enc:v2:@@@")).isInstanceOf(FieldEncryptException.class);
    }

    @Test
    void blindIndexMatchesFieldCryptoFormula() throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(KEY, "HmacSHA256"));
        byte[] bk = m.doFinal("blind-index".getBytes(StandardCharsets.UTF_8));
        m.init(new SecretKeySpec(bk, "HmacSHA256"));
        StringBuilder hex = new StringBuilder();
        for (byte b : m.doFinal("abc@x.id".getBytes(StandardCharsets.UTF_8))) hex.append(String.format("%02x", b));
        assertThat(enc.blindIndex(nik, "  ABC@x.id ")).isEqualTo(hex.toString());
        assertThat(enc.blindIndex(nik, null)).isNull();
    }

    @Test
    void unconfiguredFailsClearly() {
        FieldEncryptor none = FieldEncryptor.unconfigured(null);
        assertThat(none.configured()).isFalse();
        assertThat(none.decrypt(nik, null, "plain")).isEqualTo("plain");
        assertThatThrownBy(() -> none.encrypt(nik, null, "x")).hasMessageContaining("belum dikonfigurasi");
    }
}
