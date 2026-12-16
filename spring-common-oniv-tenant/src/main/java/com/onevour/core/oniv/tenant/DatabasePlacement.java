package com.onevour.core.oniv.tenant;

import com.onevour.core.oniv.tenant.dialect.DatabaseDialect;
import com.onevour.core.registry.model.RegistryDatabase;
import com.onevour.core.registry.model.RegistryNode;

import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Lokasi database satu tenant: node (key, engine, host, port, tier) dan nama database. Dibuat dari blok database
 * payload oniv-account (create / pindah DB) atau dari reg_tenant registry, lalu divalidasi. Kredensial tidak pernah
 * ikut; diminta ke Vault lewat {@link NodeCatalog}.
 */
public final class DatabasePlacement {

    /** key node katalog oniv-account, sama dengan reg_node.node_key */
    public static final Pattern NODE_KEY = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");

    private static final Pattern HOST = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9.-]{0,252}$");

    private final String nodeKey;
    /** key node persis seperti dikirim oniv-account; dijawab kembali di GET status (oniv membandingkan apa adanya) */
    private final String sentKey;
    private final String name;
    private final Engine engine;
    private final String host;
    private final int port;
    private final Tier tier;

    public DatabasePlacement(String nodeKey, String name, Engine engine, String host, Integer port, Tier tier) {
        this.nodeKey = normalizeKey(nodeKey);
        this.sentKey = nodeKey.trim();
        this.name = name == null ? null : name.trim().toLowerCase(Locale.ROOT);
        this.engine = Objects.requireNonNull(engine, "engine");
        this.host = host == null ? null : host.trim();
        this.port = port == null ? engine.getDefaultPort() : port;
        this.tier = tier == null ? Tier.SHARED : tier;
        validate();
    }

    /**
     * Blok database payload oniv-account: {key, name, engine, host, port, tier}. engine kosong = engine aplikasi.
     *
     * @throws TenantDatabaseException 400 bila blok tidak lengkap / tidak valid, 422 bila engine atau tier salah
     */
    public static DatabasePlacement fromPayload(Map<String, ?> database, Engine appEngine) {
        if (database == null) throw new TenantDatabaseException(400, "blok database wajib diisi oniv-account");
        String engineText = text(database.get("engine"));
        Engine engine = engineText == null ? appEngine : Engine.parse(engineText);
        if (engine != appEngine) {
            throw new TenantDatabaseException(422, "aplikasi ini memakai " + appEngine.name().toLowerCase(Locale.ROOT)
                    + ", node " + text(database.get("key")) + " memakai " + engineText);
        }
        return new DatabasePlacement(text(database.get("key")), text(database.get("name")), engine,
                text(database.get("host")), port(database.get("port")), Tier.parse(text(database.get("tier"))));
    }

    /** database tenant dari reg_tenant / reg_database registry; null bila registry belum mencatat database */
    public static DatabasePlacement fromRegistry(RegistryDatabase database, Engine appEngine) {
        if (database == null || database.getNode() == null) return null;
        RegistryNode node = database.getNode();
        Engine engine = Engine.parse(node.getEngine());
        if (engine != appEngine) {
            throw new TenantDatabaseException(422, "registry mencatat node " + node.getNodeKey() + " " + node.getEngine()
                    + ", aplikasi ini " + appEngine.name().toLowerCase(Locale.ROOT));
        }
        Integer port = node.getPort() > 0 ? node.getPort() : null;
        return new DatabasePlacement(node.getNodeKey(), database.getDatabaseName(), engine, node.getHost(), port,
                Tier.parse(node.getTier()));
    }

    /** kunci pool: satu pool per database fisik */
    public String poolKey() {
        return nodeKey + "/" + name;
    }

    /** key node kecil semua; "main" / kosong ditolak karena database utama tidak dipakai tenant */
    public static String normalizeKey(String key) {
        String value = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
        if (!NODE_KEY.matcher(value).matches()) {
            throw new TenantDatabaseException(400, "database.key harus 1-64 huruf kecil, angka, - atau _");
        }
        return value;
    }

    private void validate() {
        if (name != null) {
            if (!DatabaseDialect.DATABASE_NAME.matcher(name).matches()) {
                throw new TenantDatabaseException(400, "database.name tidak valid: " + name);
            }
        }
        if (host == null || !HOST.matcher(host).matches()) {
            throw new TenantDatabaseException(400, "database.host tidak valid untuk node " + nodeKey);
        }
        if (port < 1 || port > 65535) {
            throw new TenantDatabaseException(400, "database.port harus 1-65535 untuk node " + nodeKey);
        }
    }

    /** node tempat database ini berada */
    public Node node() {
        return new Node(nodeKey, engine, host, port, tier, tier == Tier.SHARED ? name : null);
    }

    /** URL JDBC database tenant; nama database wajib ada */
    public String jdbcUrl() {
        if (name == null) throw new TenantDatabaseException(400, "database.name wajib untuk node " + nodeKey);
        return engine.getDialect().jdbcUrl(host, port, name);
    }

    public String getNodeKey() {
        return nodeKey;
    }

    public String getSentKey() {
        return sentKey;
    }

    /** nama database; null bila oniv tidak mengirim (library memberi nama baku) */
    public String getName() {
        return name;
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

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof DatabasePlacement)) return false;
        DatabasePlacement that = (DatabasePlacement) o;
        return nodeKey.equals(that.nodeKey) && Objects.equals(name, that.name);
    }

    @Override
    public int hashCode() {
        return Objects.hash(nodeKey, name);
    }

    @Override
    public String toString() {
        return nodeKey + "/" + name + " (" + engine.name().toLowerCase(Locale.ROOT) + " " + host + ":" + port + ", " + tier + ")";
    }

    static String text(Object value) {
        return value == null || value.toString().trim().isEmpty() ? null : value.toString().trim();
    }

    static Integer port(Object value) {
        String text = text(value);
        if (text == null) return null;
        try {
            return Integer.valueOf(text.replaceAll("\\.0+$", ""));
        } catch (NumberFormatException e) {
            throw new TenantDatabaseException(400, "database.port harus angka");
        }
    }
}
