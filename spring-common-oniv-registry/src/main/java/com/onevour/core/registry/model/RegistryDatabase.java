package com.onevour.core.registry.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Objects;

/**
 * database logis (db_key) beserta node tempatnya; tanpa user / password, kredensial tetap dari Vault aplikasi
 */
@Data
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class RegistryDatabase {

    private String dbKey;

    private String databaseName;

    private RegistryNode node;

    /** database utama aplikasi (tabel global, bukan tenant) */
    private boolean main;

    /**
     * jdbc:postgresql://host:port/db atau jdbc:mariadb://host:port/db, tanpa parameter tambahan
     */
    @JsonIgnore
    public String jdbcUrl() {
        if (Objects.isNull(node)) {
            throw new IllegalStateException("database " + dbKey + " tanpa node");
        }
        return "jdbc:" + node.getEngine() + "://" + node.getHost() + ":" + node.getPort() + "/" + databaseName;
    }

    /** sama bila db_key, nama database, dan alamat node sama; dipakai untuk tahu pool perlu dibuat ulang */
    @JsonIgnore
    public boolean samePlacement(RegistryDatabase other) {
        if (Objects.isNull(other)) {
            return false;
        }
        boolean sameKey = Objects.equals(dbKey, other.dbKey) && Objects.equals(databaseName, other.databaseName);
        if (!sameKey) {
            return false;
        }
        if (Objects.isNull(node) || Objects.isNull(other.node)) {
            return Objects.isNull(node) && Objects.isNull(other.node);
        }
        return Objects.equals(node.getHost(), other.node.getHost()) && node.getPort() == other.node.getPort();
    }
}
