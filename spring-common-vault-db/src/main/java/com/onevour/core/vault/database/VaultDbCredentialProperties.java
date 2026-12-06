package com.onevour.core.vault.database;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * onevour.vault.database.*: kredensial database dari Vault yang diganti tanpa restart.
 * <pre>
 * onevour:
 *   vault:
 *     database:
 *       enabled: true
 *       mode: static              # mode bawaan semua role: static (password saja) / dynamic (user baru)
 *       modes:                    # pengecualian per role
 *         sds-absence-api-node2: dynamic
 *       main-role: sds-absence-api  # role DataSource utama Spring (kosong = tidak diikat otomatis)
 * </pre>
 */
@ConfigurationProperties(prefix = "onevour.vault.database")
public class VaultDbCredentialProperties {

    /** aktifkan komponen */
    private boolean enabled;

    /** mount database secrets engine */
    private String backend = "database";

    /** mode bawaan semua role */
    private CredentialMode mode = CredentialMode.STATIC;

    /** mode per role, menimpa mode bawaan */
    private Map<String, CredentialMode> modes = new HashMap<>();

    /** role untuk DataSource utama */
    private String mainRole;

    /** nama bean DataSource utama */
    private String mainBean = "dataSource";

    /** static role: cek berkala sebagai pengaman di samping jadwal ttl; 0 = mati */
    private Duration poll = Duration.ofMinutes(1);

    /** static role: jeda setelah ttl habis sebelum membaca password baru */
    private Duration grace = Duration.ofSeconds(2);

    /** dynamic role: batas tunggu lease pertama */
    private Duration wait = Duration.ofSeconds(30);

    public CredentialMode modeOf(String role) {
        return modes.getOrDefault(role, mode);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getBackend() {
        return backend;
    }

    public void setBackend(String backend) {
        this.backend = backend;
    }

    public CredentialMode getMode() {
        return mode;
    }

    public void setMode(CredentialMode mode) {
        this.mode = mode;
    }

    public Map<String, CredentialMode> getModes() {
        return modes;
    }

    public void setModes(Map<String, CredentialMode> modes) {
        this.modes = modes;
    }

    public String getMainRole() {
        return mainRole;
    }

    public void setMainRole(String mainRole) {
        this.mainRole = mainRole;
    }

    public String getMainBean() {
        return mainBean;
    }

    public void setMainBean(String mainBean) {
        this.mainBean = mainBean;
    }

    public Duration getPoll() {
        return poll;
    }

    public void setPoll(Duration poll) {
        this.poll = poll;
    }

    public Duration getGrace() {
        return grace;
    }

    public void setGrace(Duration grace) {
        this.grace = grace;
    }

    public Duration getWait() {
        return wait;
    }

    public void setWait(Duration wait) {
        this.wait = wait;
    }
}
