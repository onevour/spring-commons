package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.TenantDatabaseException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Header X-Provisioning-Key dari oniv-account; kunci dari Vault (app.provisioning.key), minimal 16 karakter. */
public class ProvisioningKeyGuard {

    public static final String HEADER = "X-Provisioning-Key";

    private final byte[] key;

    public ProvisioningKeyGuard(String key) {
        this.key = (key == null ? "" : key.trim()).getBytes(StandardCharsets.UTF_8);
    }

    /** @throws TenantDatabaseException 403 bila API tidak aktif atau kunci salah */
    public void check(String provided) {
        if (key.length < 16) throw new TenantDatabaseException(403, "provisioning API tidak aktif");
        byte[] value = (provided == null ? "" : provided.trim()).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(key, value)) throw new TenantDatabaseException(403, "kunci provisioning salah");
    }
}
