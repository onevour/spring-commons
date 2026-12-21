package com.onevour.core.oniv.tenant.archive;

import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;

import java.util.Base64;
import java.util.Collections;
import java.util.Map;

/**
 * Kunci arsip dari Vault transit: {@code <mount>/datakey/plaintext/<key>} membuat kunci data baru (plaintext + versi
 * terbungkus), {@code <mount>/decrypt/<key>} membukanya. Role Vault aplikasi butuh izin update pada dua path itu saja.
 */
public class VaultTransitArchiveKeys implements ArchiveKeys {

    private final VaultOperations vault;
    private final String mount;
    private final String key;

    public VaultTransitArchiveKeys(VaultOperations vault, String mount, String key) {
        this.vault = vault;
        this.mount = mount;
        this.key = key;
    }

    @Override
    public DataKey generate() {
        VaultResponse response = vault.write(mount + "/datakey/plaintext/" + key, Collections.singletonMap("bits", 256));
        Map<String, Object> data = data(response, "datakey");
        return new DataKey(Base64.getDecoder().decode((String) data.get("plaintext")), (String) data.get("ciphertext"));
    }

    @Override
    public byte[] unwrap(String wrapped) {
        VaultResponse response = vault.write(mount + "/decrypt/" + key, Collections.singletonMap("ciphertext", wrapped));
        return Base64.getDecoder().decode((String) data(response, "decrypt").get("plaintext"));
    }

    private Map<String, Object> data(VaultResponse response, String what) {
        if (response == null || response.getData() == null) {
            throw new IllegalStateException("Vault transit " + mount + "/" + what + "/" + key + " tidak memberi jawaban");
        }
        return response.getData();
    }
}
