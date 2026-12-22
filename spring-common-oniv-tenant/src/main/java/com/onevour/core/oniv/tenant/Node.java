package com.onevour.core.oniv.tenant;

import java.util.Objects;

/** Satu server database (node) katalog oniv-account / reg_node. Tanpa kredensial. */
public final class Node {

    private final String key;
    private final Engine engine;
    private final String host;
    private final int port;
    private final Tier tier;
    /** database bersama node SHARED; null untuk DEDICATED / ISOLATED atau bila belum diketahui */
    private final String sharedDatabase;

    public Node(String key, Engine engine, String host, int port, Tier tier, String sharedDatabase) {
        this.key = DatabasePlacement.normalizeKey(key);
        this.engine = Objects.requireNonNull(engine, "engine");
        this.host = Objects.requireNonNull(host, "host");
        this.port = port;
        this.tier = tier == null ? Tier.SHARED : tier;
        this.sharedDatabase = sharedDatabase;
    }

    /** node yang sama dengan database bersama yang diketahui; nilai lama dipakai bila yang baru kosong */
    Node withSharedDatabase(String database) {
        return database == null || database.equals(sharedDatabase) ? this : new Node(key, engine, host, port, tier, database);
    }

    public String jdbcUrl(String database) {
        return engine.getDialect().jdbcUrl(host, port, database);
    }

    public String serverUrl() {
        return engine.getDialect().serverUrl(host, port);
    }

    /** URL JDBC dengan TLS terverifikasi (pindah DB tls_required) */
    public String verifiedJdbcUrl(String database, DatabaseTls tls) {
        return engine.getDialect().verifiedJdbcUrl(host, port, database, tls.getCaPath());
    }

    public String verifiedServerUrl(DatabaseTls tls) {
        return engine.getDialect().verifiedServerUrl(host, port, tls.getCaPath());
    }

    public String getKey() {
        return key;
    }

    public Engine getEngine() {
        return engine;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public Tier getTier() {
        return tier;
    }

    public String getSharedDatabase() {
        return sharedDatabase;
    }

    /** alamat dan jenis sama (database bersama tidak dihitung) */
    boolean sameAddress(Node other) {
        return other != null && key.equals(other.key) && engine == other.engine && host.equals(other.host)
                && port == other.port && tier == other.tier;
    }

    @Override
    public String toString() {
        return key + " " + host + ":" + port + " " + tier;
    }
}
