package com.onevour.core.vault.database;

import java.time.Duration;
import java.util.Objects;

/**
 * User dan password database dari Vault. ttl: static role = sisa waktu sampai Vault mengganti password, dynamic =
 * sisa lease. Password tidak ikut toString agar tidak pernah tertulis ke log.
 */
public final class DbCredential {

    private final String username;

    private final String password;

    private final Duration ttl;

    public DbCredential(String username, String password, Duration ttl) {
        this.username = Objects.requireNonNull(username, "username");
        this.password = Objects.requireNonNull(password, "password");
        this.ttl = Objects.isNull(ttl) ? Duration.ZERO : ttl;
    }

    public String getUsername() {
        return username;
    }

    public String getPassword() {
        return password;
    }

    public Duration getTtl() {
        return ttl;
    }

    /** user dan password sama (ttl diabaikan) */
    public boolean sameLogin(DbCredential other) {
        return Objects.nonNull(other) && username.equals(other.username) && password.equals(other.password);
    }

    @Override
    public String toString() {
        return "DbCredential{username=" + username + ", ttl=" + ttl + "}";
    }
}
