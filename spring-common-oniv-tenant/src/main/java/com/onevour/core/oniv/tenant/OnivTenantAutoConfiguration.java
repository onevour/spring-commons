package com.onevour.core.oniv.tenant;

import com.onevour.core.oniv.tenant.move.JdbcMoveStore;
import com.onevour.core.oniv.tenant.move.MoveStore;
import com.onevour.core.oniv.tenant.move.TenantDataMover;
import com.onevour.core.oniv.tenant.move.TenantRows;
import com.onevour.core.oniv.tenant.move.TenantMoveService;
import com.onevour.core.oniv.tenant.provisioning.ProvisioningController;
import com.onevour.core.oniv.tenant.provisioning.ProvisioningKeyGuard;
import com.onevour.core.oniv.tenant.provisioning.ProvisioningPath;
import com.onevour.core.oniv.tenant.provisioning.TenantDatabaseCreator;
import com.onevour.core.oniv.tenant.provisioning.TenantProvisioningService;
import com.onevour.core.oniv.tenant.provisioning.TenantPurgeService;
import com.onevour.core.oniv.tenant.provisioning.FilePurgeQueue;
import com.onevour.core.oniv.tenant.provisioning.FilePurgeWorker;
import com.onevour.core.oniv.tenant.provisioning.TenantFileStore;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import com.onevour.core.oniv.tenant.provisioning.TenantSchema;
import com.onevour.core.oniv.tenant.provisioning.TenantSeeder;
import com.onevour.core.registry.RegistryAutoConfiguration;
import com.onevour.core.registry.RegistryClient;
import com.onevour.core.registry.TenantCache;
import com.onevour.core.vault.database.VaultDbCredentialAutoConfiguration;
import com.onevour.core.vault.database.VaultDbCredentials;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.AutoConfigureBefore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;

import java.time.Clock;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Satu mekanisme database untuk semua aplikasi integrasi oniv: database utama dan database tenant dari registry,
 * user dari Vault. Aktif bila app.database.engine diisi dan registry aktif (onevour.registry.enabled=true).
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "app.database", name = "engine")
@AutoConfigureAfter({RegistryAutoConfiguration.class, VaultDbCredentialAutoConfiguration.class})
@AutoConfigureBefore(DataSourceAutoConfiguration.class)
@EnableConfigurationProperties(TenantDatabaseProperties.class)
public class OnivTenantAutoConfiguration {

    @Bean
    public MainDatabase mainDatabase(TenantDatabaseProperties properties, ObjectProvider<RegistryClient> client,
                                     Environment environment) {
        boolean localProfile = environment.acceptsProfiles(Profiles.of("local", "test"));
        RegistryClient registry = properties.getLocal().isSet() ? null : client.getIfAvailable();
        if (!properties.getLocal().isSet() && registry == null) {
            throw new IllegalStateException("database utama dibaca dari registry: set onevour.registry.enabled=true");
        }
        MainDatabase main = MainDatabase.resolve(properties, registry, localProfile);
        log.info("database utama {} ({})", main.getPlacement(), main.isLocal() ? "app.database.local" : "registry");
        return main;
    }

    @Bean
    public NodeCredentials nodeCredentials(TenantDatabaseProperties properties, ObjectProvider<VaultDbCredentials> vault) {
        if (properties.getLocal().isSet()) {
            return NodeCredentials.local(properties.getLocal().getUsername(), properties.getLocal().getPassword());
        }
        VaultDbCredentials credentials = vault.getIfAvailable();
        if (credentials == null) {
            throw new IllegalStateException("user database dari Vault: set onevour.vault.database.enabled=true");
        }
        return NodeCredentials.vault(credentials, properties.getVault().getRole());
    }

    @Bean
    public NodeCatalog nodeCatalog(TenantDatabaseProperties properties, NodeCredentials credentials, MainDatabase main) {
        NodeCatalog catalog = new NodeCatalog(properties.getEngine(), credentials);
        catalog.setMain(main.node());
        return catalog;
    }

    /** pool database utama (tabel global aplikasi) */
    @Bean(destroyMethod = "close")
    public HikariDataSource mainDataSource(MainDatabase main, NodeCatalog catalog, TenantDatabaseProperties properties) {
        HikariDataSource pool = new HikariDataSource();
        pool.setPoolName("main");
        pool.setDriverClassName(main.getPlacement().getEngine().getDialect().driverClassName());
        pool.setJdbcUrl(main.jdbcUrl());
        pool.setConnectionInitSql(TenantPools.sessionInitSql(main.getPlacement().getEngine(), properties.getSessionInitSql()));
        pool.setMaximumPoolSize(TenantPools.MAX_POOL);
        pool.setConnectionTimeout(TenantPools.CONNECT.toMillis());
        catalog.bind(main.getPlacement().getNodeKey(), pool);
        return pool;
    }

    @Bean(destroyMethod = "close")
    public TenantPools tenantPools(NodeCatalog catalog, TenantDatabaseProperties properties) {
        TenantPools pools = new TenantPools(catalog);
        pools.setAppSessionSql(properties.getSessionInitSql());
        return pools;
    }

    @Bean
    public TenantRouting tenantRouting(TenantCache cache, RegistryClient client, NodeCatalog catalog, TenantPools pools) {
        return new TenantRouting(cache, client, catalog, pools);
    }

    /** DataSource yang dipakai JPA / JdbcTemplate / Flyway aplikasi: tenant dari TenantContext, tanpa tenant = utama */
    @Bean
    @Primary
    public TenantDataSource dataSource(HikariDataSource mainDataSource, TenantRouting routing) {
        return new TenantDataSource(mainDataSource, routing);
    }

    @Bean
    public TenantDatabaseCreator tenantDatabaseCreator(NodeCatalog catalog) {
        return new TenantDatabaseCreator(catalog);
    }

    /** provisioning API aktif bila aplikasi menyediakan TenantSchema dan TenantSeeder */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication
    @ConditionalOnBean({TenantSchema.class, TenantSeeder.class})
    public static class Provisioning {

        @Bean
        public TenantProvisioningService tenantProvisioningService(TenantRouting routing, NodeCatalog catalog,
                                                                   TenantDatabaseCreator creator, TenantSchema schema,
                                                                   TenantSeeder seeder) {
            return new TenantProvisioningService(routing, catalog, creator, schema, seeder);
        }

        @Bean
        public MoveStore tenantMoveStore(HikariDataSource mainDataSource) {
            return new JdbcMoveStore(mainDataSource);
        }

        @Bean(destroyMethod = "shutdownNow")
        public ExecutorService tenantMoveExecutor() {
            return Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "tenant-move");
                thread.setDaemon(true);
                return thread;
            });
        }

        @Bean
        public TenantMoveService tenantMoveService(TenantRouting routing, NodeCatalog catalog, TenantPools pools,
                                                   TenantDatabaseCreator creator, TenantSchema schema,
                                                   ObjectProvider<TenantDataMover> mover, MoveStore store,
                                                   TenantDatabaseProperties properties,
                                                   ExecutorService tenantMoveExecutor) {
            TenantDataMover dataMover = mover.getIfAvailable(() -> new TenantDataMover() {
            });
            TenantRows rows = new TenantRows(properties.getEngine().getDialect(), dataMover);
            return new TenantMoveService(routing, catalog, pools, creator, schema, rows, store, tenantMoveExecutor,
                    duration -> Thread.sleep(duration.toMillis()), Clock.systemUTC());
        }

        /** hapus permanen tenant yang dicabut oniv; tabel dari TenantDataMover (PURGE), tanpa hook = 501 */
        @Bean
        public TenantPurgeService tenantPurgeService(TenantRouting routing, TenantPools pools, TenantDatabaseCreator creator,
                                                     ObjectProvider<TenantDataMover> mover, TenantSeeder seeder,
                                                     TenantDatabaseProperties properties,
                                                     ObjectProvider<FilePurgeQueue> files) {
            TenantDataMover dataMover = mover.getIfAvailable(() -> new TenantDataMover() {
            });
            TenantRows rows = new TenantRows(properties.getEngine().getDialect(), dataMover);
            return new TenantPurgeService(routing, pools, creator, rows, seeder, Clock.systemUTC(), files.getIfAvailable());
        }
    }

    /**
     * antrean hapus file tenant setelah purge: aktif bila aplikasi menyediakan {@link TenantFileStore}. Worker berjalan
     * tiap 30 detik di thread sendiri; aman di banyak instance (FOR UPDATE SKIP LOCKED).
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication
    @ConditionalOnBean({TenantSchema.class, TenantSeeder.class, TenantFileStore.class})
    public static class FilePurge {

        @Bean
        public FilePurgeQueue tenantFilePurgeQueue(HikariDataSource mainDataSource) {
            return new FilePurgeQueue(mainDataSource);
        }

        @Bean
        public FilePurgeWorker tenantFilePurgeWorker(FilePurgeQueue tenantFilePurgeQueue, TenantFileStore store) {
            return new FilePurgeWorker(tenantFilePurgeQueue, store, Clock.systemUTC());
        }

        @Bean(destroyMethod = "shutdownNow")
        public ScheduledExecutorService tenantFilePurgeScheduler(FilePurgeWorker tenantFilePurgeWorker) {
            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "tenant-file-purge");
                thread.setDaemon(true);
                return thread;
            });
            scheduler.scheduleWithFixedDelay(tenantFilePurgeWorker, 30, 30, TimeUnit.SECONDS);
            return scheduler;
        }

        /**
         * Saat start: tabel semua database tenant diperbarui (TenantSchema idempoten), lalu pindah DB yang terputus
         * dipulihkan. Tenant yang gagal dimigrasi dicatat di log, tenant lain tetap jalan.
         */
        @Bean
        public SmartInitializingSingleton tenantStartup(TenantRouting routing, TenantSchema schema, TenantMoveService moves,
                                                        TenantDatabaseProperties properties) {
            return () -> {
                if (!properties.isMigrateOnStart()) log.info("migrasi tenant saat start dimatikan (app.database.migrate-on-start=false)");
                for (RoutedTenant tenant : properties.isMigrateOnStart() ? routing.all() : Collections.<RoutedTenant>emptyList()) {
                    try {
                        TenantContext.run(tenant.getTenantKey(), () -> schema.migrate(routing.dataSource(tenant), tenant));
                    } catch (RuntimeException e) {
                        log.error("migrasi database tenant {} gagal", tenant.getTenantKey(), e);
                    }
                }
                moves.recover();
            };
        }

        @Bean
        public ProvisioningController provisioningController(@Value("${app.provisioning.key:}") String key,
                                                             @Value("${server.servlet.context-path:}") String contextPath,
                                                             TenantProvisioningService service, TenantMoveService moves,
                                                             TenantPurgeService purges) {
            if (ProvisioningPath.mappingFor(contextPath) == null) {
                throw new IllegalStateException("server.servlet.context-path harus kosong atau /api supaya provisioning di "
                        + ProvisioningPath.URL + " (sekarang '" + contextPath + "')");
            }
            return new ProvisioningController(new ProvisioningKeyGuard(key), service, moves, purges);
        }
    }
}
