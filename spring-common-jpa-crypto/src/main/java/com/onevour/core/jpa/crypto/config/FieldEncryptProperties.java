package com.onevour.core.jpa.crypto.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code spring-common.jpa.crypto.*}
 * <pre>
 * spring-common.jpa.crypto:
 *   enabled: true                 # default true
 *   key: ${FIELD_KEY:}            # base64 AES 128/192/256; wajib bila ada @FieldEncrypt (kecuali bean FieldKeyResolver)
 *   key-id: k1                    # id kunci di header ciphertext
 *   require-enhancement: false    # true = startup gagal bila entity belum diproses FieldEncryptEnhancer
 * </pre>
 */
@ConfigurationProperties(prefix = "spring-common.jpa.crypto")
public class FieldEncryptProperties {

    private boolean enabled = true;
    private String key;
    private String keyId = "k1";
    private boolean requireEnhancement;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getKey() {
        return key;
    }

    public void setKey(String key) {
        this.key = key;
    }

    public String getKeyId() {
        return keyId;
    }

    public void setKeyId(String keyId) {
        this.keyId = keyId;
    }

    public boolean isRequireEnhancement() {
        return requireEnhancement;
    }

    public void setRequireEnhancement(boolean requireEnhancement) {
        this.requireEnhancement = requireEnhancement;
    }

    @Override
    public String toString() {
        return "FieldEncryptProperties{enabled=" + enabled + ", key=" + (key == null || key.isEmpty() ? "-" : "***")
                + ", keyId=" + keyId + ", requireEnhancement=" + requireEnhancement + "}";
    }
}
