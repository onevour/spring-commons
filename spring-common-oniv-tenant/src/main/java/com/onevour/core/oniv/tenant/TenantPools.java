package com.onevour.core.oniv.tenant;

import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Satu pool per database fisik (node + nama database); tenant SHARED di database yang sama memakai pool yang sama.
 * Ukuran pool ditetapkan library, tidak disetel per aplikasi.
 */
@Slf4j
public class TenantPools implements AutoCloseable {

    static final int MAX_POOL = 10;
    static final Duration IDLE = Duration.ofMinutes(10);
    static final Duration CONNECT = Duration.ofSeconds(10);

    private final NodeCatalog catalog;

    private final Map<String, Pool> pools = new ConcurrentHashMap<>();

    /** pool yang sedang dipakai pindah DB: tidak ditutup {@link #retain} walau belum ada tenant di sana */
    private final Set<String> pinned = ConcurrentHashMap.newKeySet();

    /** SQL aplikasi setelah SQL dialek di setiap koneksi baru (app.database.session-init-sql); null = tidak ada */
    private String appSessionSql;

    public TenantPools(NodeCatalog catalog) {
        this.catalog = catalog;
    }

    public void setAppSessionSql(String appSessionSql) {
        this.appSessionSql = appSessionSql;
    }

    /** SQL tiap koneksi baru: SQL dialek (zona sesi UTC) lalu SQL aplikasi bila ada */
    public static String sessionInitSql(Engine engine, String appSql) {
        String dialectSql = engine.getDialect().sessionInitSql();
        if (appSql == null || appSql.trim().isEmpty()) return dialectSql;
        return dialectSql + "; " + appSql.trim();
    }

    /** pool database tenant; dibuat saat pertama dipakai */
    public DataSource get(DatabasePlacement placement) {
        return pools.computeIfAbsent(placement.poolKey(), key -> {
            Node node = catalog.learn(placement);
            log.info("pool database tenant {} dibuka di {}", key, node);
            return new Pool(node.getKey(), open(node, placement.getName()));
        }).dataSource;
    }

    /** tutup pool yang tidak dipakai tenant mana pun lagi (setelah pindah / purge) */
    public void retain(Collection<String> usedPoolKeys) {
        Set<String> used = new HashSet<>(usedPoolKeys);
        for (String key : pools.keySet()) {
            if (!used.contains(key) && !pinned.contains(key)) close(key);
        }
    }

    public void pin(DatabasePlacement placement) {
        pinned.add(placement.poolKey());
    }

    public void unpin(DatabasePlacement placement) {
        pinned.remove(placement.poolKey());
    }

    public void close(String poolKey) {
        Pool pool = pools.remove(poolKey);
        if (pool == null) return;
        log.info("pool database tenant {} ditutup", poolKey);
        release(pool.nodeKey, pool.dataSource);
    }

    public Set<String> keys() {
        return new HashSet<>(pools.keySet());
    }

    @Override
    public void close() {
        for (String key : pools.keySet()) close(key);
    }

    /** pool Hikari dengan user runtime node dari Vault */
    protected DataSource open(Node node, String database) {
        HikariDataSource pool = new HikariDataSource();
        pool.setPoolName("tenant-" + node.getKey() + "-" + database);
        pool.setDriverClassName(node.getEngine().getDialect().driverClassName());
        pool.setJdbcUrl(node.jdbcUrl(database));
        pool.setConnectionInitSql(sessionInitSql(node.getEngine(), appSessionSql));
        pool.setMaximumPoolSize(MAX_POOL);
        pool.setMinimumIdle(1);
        pool.setIdleTimeout(IDLE.toMillis());
        pool.setConnectionTimeout(CONNECT.toMillis());
        catalog.bind(node.getKey(), pool);
        return pool;
    }

    protected void release(String nodeKey, DataSource dataSource) {
        if (dataSource instanceof HikariDataSource) {
            HikariDataSource pool = (HikariDataSource) dataSource;
            catalog.unbind(nodeKey, pool);
            pool.close();
        }
    }

    private static final class Pool {
        final String nodeKey;
        final DataSource dataSource;

        Pool(String nodeKey, DataSource dataSource) {
            this.nodeKey = nodeKey;
            this.dataSource = dataSource;
        }
    }
}
