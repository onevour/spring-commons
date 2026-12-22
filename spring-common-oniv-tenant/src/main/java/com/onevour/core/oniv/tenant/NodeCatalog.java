package com.onevour.core.oniv.tenant;

import com.onevour.core.registry.model.RegistryNode;
import com.onevour.core.vault.database.DbCredential;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Semua node database yang dikenal aplikasi dan cara konek ke masing-masing. Tidak ada setting per node: node
 * dikenal dari blok database payload oniv-account ({@link #learn(DatabasePlacement)}) dan dari reg_node registry
 * ({@link #learn(RegistryNode)}). User dari {@link NodeCredentials}.
 */
@Slf4j
public class NodeCatalog {

    private final Engine engine;

    private final NodeCredentials credentials;

    private final Map<String, Node> nodes = new ConcurrentHashMap<>();

    /** TLS terverifikasi untuk koneksi pindah DB tls_required (app.database.tls.ca-path) */
    private volatile DatabaseTls tls = DatabaseTls.DEFAULT;

    /** key node database utama aplikasi (dari registry); null sebelum diketahui */
    private volatile String mainKey;

    public NodeCatalog(Engine engine, NodeCredentials credentials) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.credentials = Objects.requireNonNull(credentials, "credentials");
    }

    public Engine getEngine() {
        return engine;
    }

    public DatabaseTls getTls() {
        return tls;
    }

    public void setTls(DatabaseTls tls) {
        this.tls = tls == null ? DatabaseTls.DEFAULT : tls;
    }

    /** node database utama aplikasi; role Vault tanpa akhiran node */
    public void setMain(Node main) {
        learn(main);
        this.mainKey = main.getKey();
    }

    public boolean isMain(String nodeKey) {
        return mainKey != null && mainKey.equals(DatabasePlacement.normalizeKey(nodeKey));
    }

    /** node dari payload oniv-account; database bersama node SHARED ikut dicatat */
    public Node learn(DatabasePlacement placement) {
        return learn(placement.node());
    }

    /** node dari reg_node registry; node beda engine diabaikan (milik aplikasi lain) */
    public Optional<Node> learn(RegistryNode registry) {
        if (registry == null || registry.getHost() == null) return Optional.empty();
        Engine nodeEngine = Engine.parse(registry.getEngine());
        if (nodeEngine != engine) return Optional.empty();
        int port = registry.getPort() > 0 ? registry.getPort() : engine.getDefaultPort();
        return Optional.of(learn(new Node(registry.getNodeKey(), nodeEngine, registry.getHost(), port,
                Tier.parse(registry.getTier()), null)));
    }

    /** catat / perbarui node; database bersama lama dipertahankan bila yang baru kosong */
    public Node learn(Node node) {
        if (node.getEngine() != engine) {
            throw new TenantDatabaseException(422, "aplikasi ini memakai " + engine + ", node " + node.getKey() + " " + node.getEngine());
        }
        return nodes.compute(node.getKey(), (key, old) -> {
            if (old == null) {
                log.info("node database {} dikenal: {}", key, node);
                return node;
            }
            if (!old.sameAddress(node)) log.info("node database {} berubah: {} -> {}", key, old, node);
            String shared = node.getSharedDatabase() != null ? node.getSharedDatabase() : old.getSharedDatabase();
            return node.withSharedDatabase(shared);
        });
    }

    public Optional<Node> find(String nodeKey) {
        return Optional.ofNullable(nodes.get(DatabasePlacement.normalizeKey(nodeKey)));
    }

    /** @throws TenantDatabaseException 422 bila node belum dikenal (oniv belum mengirim alamatnya) */
    public Node require(String nodeKey) {
        String key = DatabasePlacement.normalizeKey(nodeKey);
        return find(key).orElseThrow(() -> new TenantDatabaseException(422,
                "node " + key + " belum dikenal: kirim database.host / port / tier dari oniv-account"));
    }

    public DbCredential runtime(String nodeKey) {
        return credentials.runtime(nodeKey, isMain(nodeKey));
    }

    public DbCredential provisioner(String nodeKey) {
        return credentials.provisioner(nodeKey, isMain(nodeKey));
    }

    /** pasang user runtime node ke pool (Vault: ikut rotasi) */
    public void bind(String nodeKey, HikariDataSource pool) {
        credentials.bind(nodeKey, isMain(nodeKey), pool);
    }

    public void unbind(String nodeKey, HikariDataSource pool) {
        credentials.unbind(nodeKey, isMain(nodeKey), pool);
    }
}
