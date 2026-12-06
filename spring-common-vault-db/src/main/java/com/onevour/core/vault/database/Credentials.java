package com.onevour.core.vault.database;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

final class Credentials {

    private Credentials() {
    }

    static DbCredential from(String path, Map<String, Object> data, Duration ttl) {
        Object username = Objects.isNull(data) ? null : data.get("username");
        Object password = Objects.isNull(data) ? null : data.get("password");
        if (Objects.isNull(username) || Objects.isNull(password)) {
            throw new IllegalStateException("kredensial Vault " + path + " tanpa username / password");
        }
        return new DbCredential(username.toString(), password.toString(), ttl);
    }
}
