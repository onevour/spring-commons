package com.onevour.core.jpa.crypto.it;

import com.onevour.core.jpa.crypto.BlindIndexKeyProvider;
import com.onevour.core.jpa.crypto.FieldContext;
import com.onevour.core.jpa.crypto.FieldKey;
import com.onevour.core.jpa.crypto.FieldKeyResolver;
import com.onevour.core.jpa.crypto.LegacyFieldFormat;
import com.onevour.core.jpa.crypto.SingleKeyFieldKeyResolver;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;

@SpringBootApplication
public class TestApp {

    /** kunci uji (bukan rahasia) */
    public static final byte[] KEY = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
    public static final String KEY_B64 = Base64.getEncoder().encodeToString(KEY);

    /** resolver penghitung: jumlah decryptionKey() = jumlah dekripsi */
    public static class SpyResolver implements FieldKeyResolver, BlindIndexKeyProvider {
        public final AtomicInteger decrypts = new AtomicInteger();
        private final SingleKeyFieldKeyResolver delegate = new SingleKeyFieldKeyResolver("k1", KEY);

        @Override
        public FieldKey encryptionKey(FieldContext context) {
            return delegate.encryptionKey(context);
        }

        @Override
        public FieldKey decryptionKey(String keyId, FieldContext context) {
            decrypts.incrementAndGet();
            return delegate.decryptionKey(keyId, context);
        }

        @Override
        public byte[] blindIndexKey(FieldContext context) {
            return delegate.blindIndexKey(context);
        }
    }

    @Bean
    @ConditionalOnProperty("test.spy")
    SpyResolver spyResolver() {
        return new SpyResolver();
    }

    /** format lama uji: "enc:v0:" + base64(plaintext) */
    @Bean
    LegacyFieldFormat v0() {
        return new LegacyFieldFormat() {
            @Override
            public boolean accepts(String raw) {
                return raw.startsWith("enc:v0:");
            }

            @Override
            public String decrypt(String raw, FieldContext ctx) {
                return new String(Base64.getDecoder().decode(raw.substring(7)), StandardCharsets.UTF_8);
            }
        };
    }

    public static String v0(String plain) {
        return "enc:v0:" + Base64.getEncoder().encodeToString(plain.getBytes(StandardCharsets.UTF_8));
    }
}
