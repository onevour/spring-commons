package com.onevour.core.oniv.tenant;

import com.onevour.core.oniv.tenant.move.ChangeCapture;
import com.onevour.core.oniv.tenant.move.JdbcMoveStore;
import com.onevour.core.oniv.tenant.move.MoveLimits;
import com.onevour.core.oniv.tenant.move.TriggerChangeCapture;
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
import com.onevour.core.oniv.tenant.provisioning.PurgeStore;
import com.onevour.core.oniv.tenant.provisioning.TenantSizeService;
import com.onevour.core.oniv.tenant.provisioning.TenantArchiveRestoreService;
import com.onevour.core.oniv.tenant.archive.ArchiveExpiry;
import com.onevour.core.oniv.tenant.archive.ArchiveKeys;
import com.onevour.core.oniv.tenant.archive.ArchiveStore;
import com.onevour.core.oniv.tenant.archive.LocalArchiveStorage;
import com.onevour.core.oniv.tenant.archive.TenantArchiveStorage;
import com.onevour.core.oniv.tenant.archive.TenantArchiver;
import com.onevour.core.oniv.tenant.export.ExportStore;
import com.onevour.core.oniv.tenant.export.LocalExportStorage;
import com.onevour.core.oniv.tenant.export.TenantExportService;
import com.onevour.core.oniv.tenant.export.TenantExportStorage;
import com.onevour.core.oniv.tenant.export.TenantExporter;
import com.onevour.core.oniv.tenant.archive.VaultTransitArchiveKeys;
import com.onevour.core.oniv.tenant.move.TenantTables;
import com.onevour.core.oniv.tenant.move.MovePurpose;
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
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.AutoConfigureBefore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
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
        catalog.setTls(DatabaseTls.of(properties.getTls().getCaPath()));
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

        /**
         * pindah DB biasa dan online (2.6.0). Penangkap perubahan baku: trigger ({@link TriggerChangeCapture}, PostgreSQL
         * dan MariaDB); bean ChangeCapture aplikasi menggantinya. Batas pindah online: onevour.tenant.move.*
         * ({@link MoveLimits}).
         */
        @Bean
        public TenantMoveService tenantMoveService(TenantRouting routing, NodeCatalog catalog, TenantPools pools,
                                                   TenantDatabaseCreator creator, TenantSchema schema,
                                                   ObjectProvider<TenantDataMover> mover, MoveStore store,
                                                   TenantDatabaseProperties properties,
                                                   ExecutorService tenantMoveExecutor, ObjectProvider<ChangeCapture> capture,
                                                   Environment environment) {
            TenantDataMover dataMover = mover.getIfAvailable(() -> new TenantDataMover() {
            });
            TenantRows rows = new TenantRows(properties.getEngine().getDialect(), dataMover);
            ChangeCapture changes = capture.getIfAvailable(() -> new TriggerChangeCapture(properties.getEngine().getDialect()));
            MoveLimits limits = Binder.get(environment).bind("onevour.tenant.move", MoveLimits.class).orElseGet(MoveLimits::new);
            return new TenantMoveService(routing, catalog, pools, creator, schema, rows, store, tenantMoveExecutor,
                    duration -> Thread.sleep(duration.toMillis()), Clock.systemUTC(), changes, limits);
        }

        @Bean
        public PurgeStore tenantPurgeStore(HikariDataSource mainDataSource) {
            return new PurgeStore(mainDataSource);
        }

        @Bean(destroyMethod = "shutdownNow")
        public ExecutorService tenantPurgeExecutor() {
            return Executors.newFixedThreadPool(2, runnable -> {
                Thread thread = new Thread(runnable, "tenant-purge");
                thread.setDaemon(true);
                return thread;
            });
        }

        /**
         * hapus permanen tenant yang dicabut oniv (job async, per batch, bisa dilanjutkan); tabel dari TenantDataMover
         * (PURGE), tanpa hook = 501. Prod (profil prod, atau onevour.tenant.purge.archive.required=true): tanpa arsip
         * aktif = 409 ARCHIVE_REQUIRED.
         */
        @Bean
        public TenantPurgeService tenantPurgeService(TenantRouting routing, TenantPools pools, TenantDatabaseCreator creator,
                                                     ObjectProvider<TenantDataMover> mover, TenantSeeder seeder,
                                                     TenantDatabaseProperties properties,
                                                     ObjectProvider<FilePurgeQueue> files, PurgeStore tenantPurgeStore,
                                                     ExecutorService tenantPurgeExecutor,
                                                     ObjectProvider<TenantArchiver> archiver, Environment environment) {
            TenantDataMover dataMover = mover.getIfAvailable(() -> new TenantDataMover() {
            });
            TenantRows rows = new TenantRows(properties.getEngine().getDialect(), dataMover);
            boolean prod = environment.acceptsProfiles(Profiles.of("prod"));
            boolean required = environment.getProperty("onevour.tenant.purge.archive.required", Boolean.class, prod);
            if (prod && !required) log.warn("purge prod tanpa arsip diizinkan (onevour.tenant.purge.archive.required=false)");
            return new TenantPurgeService(routing, pools, creator, rows, seeder, Clock.systemUTC(), files.getIfAvailable(),
                    tenantPurgeStore, tenantPurgeExecutor, archiver.getIfAvailable(), required, TenantPurgeService.SYNC_WAIT);
        }

        /** job purge yang terputus (restart / instance mati) diambil lagi tiap menit */
        @Bean(destroyMethod = "shutdownNow")
        public ScheduledExecutorService tenantPurgeResumer(TenantPurgeService tenantPurgeService) {
            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "tenant-purge-resume");
                thread.setDaemon(true);
                return thread;
            });
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    tenantPurgeService.resumeStale();
                } catch (RuntimeException e) {
                    log.warn("cek job purge terputus gagal: {}", e.getMessage());
                }
            }, 60, 60, TimeUnit.SECONDS);
            return scheduler;
        }

        @Bean
        public TenantSizeService tenantSizeService(TenantRouting routing, ObjectProvider<TenantDataMover> mover,
                                                   TenantDatabaseProperties properties) {
            TenantDataMover dataMover = mover.getIfAvailable(() -> new TenantDataMover() {
            });
            return new TenantSizeService(routing, properties.getEngine().getDialect(), dataMover, Clock.systemUTC());
        }
    }

    /**
     * bucket S3 privat khusus ekspor (2.8.0): onevour.tenant.export.s3.bucket + endpoint, region (baku us-east-1),
     * access-key, secret-key (dari Vault / Consul aplikasi, bukan di file). Tidak pernah memakai bucket aplikasi lain
     * secara otomatis. Bucket diperiksa privat saat start ({@link com.onevour.core.oniv.tenant.export.S3ExportStorage#verify});
     * publik / tidak bisa dipastikan = tidak dipakai (log ERROR), ekspor memakai tempat berikutnya.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = {"software.amazon.awssdk.services.s3.S3Client", "software.amazon.awssdk.services.s3.presigner.S3Presigner"})
    @ConditionalOnProperty(prefix = "onevour.tenant.export.s3", name = "bucket")
    public static class ExportBucket {

        @Bean(destroyMethod = "close")
        public com.onevour.core.oniv.tenant.export.S3ExportStorage tenantExportBucket(Environment environment) {
            String bucket = environment.getRequiredProperty("onevour.tenant.export.s3.bucket").trim();
            String endpoint = environment.getProperty("onevour.tenant.export.s3.endpoint", "").trim();
            String region = environment.getProperty("onevour.tenant.export.s3.region", "us-east-1").trim();
            String accessKey = environment.getProperty("onevour.tenant.export.s3.access-key", "");
            String secretKey = environment.getProperty("onevour.tenant.export.s3.secret-key", "");
            com.onevour.core.oniv.tenant.export.S3ExportStorage storage = com.onevour.core.oniv.tenant.export.S3ExportStorage.build(bucket,
                    endpoint.isEmpty() ? null : java.net.URI.create(endpoint), region, accessKey, secretKey);
            storage.verify();
            return storage;
        }
    }

    /**
     * ekspor data tenant untuk pelanggan (2.7.0). Tempat file, berurutan: bean {@link TenantExportStorage} yang
     * {@link TenantExportStorage#usable() bisa dipakai} (bucket ekspor privat), folder onevour.tenant.export.local-dir
     * (volume yang di-mount), bean {@link TenantArchiveStorage} aplikasi (bucket arsip, key di bawah exports/), folder
     * onevour.tenant.archive.local-dir. Tidak ada satu pun = ekspor 404 NOT_IMPLEMENTED (tidak pernah di folder sementara
     * sistem: hilang saat container diganti). Batas: onevour.tenant.export.max-bytes (baku 2 GB, 0 = tanpa batas, oniv
     * boleh mengirim batas per paket), part-bytes (baku 1 GB per ZIP), max-duration (baku 3 jam), queue-max-delay (baku
     * 1 jam). Konsistensi onevour.tenant.export.consistency AUTO / SNAPSHOT / TABLE / CHUNK (snapshot=false lama = CHUNK),
     * snapshot-max-bytes (256 MB), snapshot-max-duration (5 menit), statement-timeout (10 menit). Mati dengan
     * onevour.tenant.export.enabled=false.
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication
    @ConditionalOnBean({TenantSchema.class, TenantSeeder.class})
    @ConditionalOnProperty(prefix = "onevour.tenant.export", name = "enabled", havingValue = "true", matchIfMissing = true)
    public static class Export {

        @Bean
        public ExportStore tenantExportStore(HikariDataSource mainDataSource, Environment environment) {
            ExportStore store = new ExportStore(mainDataSource);
            store.setMaxDelay(environment.getProperty("onevour.tenant.export.queue-max-delay", java.time.Duration.class, java.time.Duration.ofHours(1)));
            return store;
        }

        @Bean(destroyMethod = "shutdownNow")
        public ExecutorService tenantExportExecutor() {
            return Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "tenant-export");
                thread.setDaemon(true);
                return thread;
            });
        }

        @Bean(destroyMethod = "shutdownNow")
        public java.util.concurrent.ScheduledExecutorService tenantExportQueue() {
            return Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "tenant-export-queue");
                thread.setDaemon(true);
                return thread;
            });
        }

        @Bean
        public TenantExportService tenantExportService(TenantRouting routing, TenantSeeder seeder, ObjectProvider<TenantDataMover> mover,
                                                       TenantDatabaseProperties properties, ExportStore tenantExportStore,
                                                       ExecutorService tenantExportExecutor,
                                                       java.util.concurrent.ScheduledExecutorService tenantExportQueue,
                                                       ObjectProvider<TenantExportStorage> storage,
                                                       ObjectProvider<TenantArchiveStorage> archiveStorage,
                                                       ObjectProvider<TenantFileStore> files, ObjectProvider<TenantPurgeService> purges,
                                                       ObjectProvider<TenantSizeService> sizes, Environment environment) {
            TenantDataMover dataMover = mover.getIfAvailable(() -> new TenantDataMover() {
            });
            TenantExportStorage exportStorage = exportStorage(storage, archiveStorage, environment);
            if (exportStorage == null) {
                log.warn("ekspor tenant tidak aktif: tidak ada TenantExportStorage / TenantArchiveStorage atau "
                        + "onevour.tenant.export.local-dir / onevour.tenant.archive.local-dir");
            }
            String application = environment.getProperty("onevour.registry.application", "app");
            long maxBytes = environment.getProperty("onevour.tenant.export.max-bytes", Long.class, 2L * 1024 * 1024 * 1024);
            boolean snapshot = environment.getProperty("onevour.tenant.export.snapshot", Boolean.class, true);
            com.onevour.core.oniv.tenant.export.ExportConsistency consistency = snapshot
                    ? com.onevour.core.oniv.tenant.export.ExportConsistency.parse(environment.getProperty("onevour.tenant.export.consistency"))
                    : com.onevour.core.oniv.tenant.export.ExportConsistency.CHUNK;
            TenantExporter exporter = null;
            if (exportStorage != null) {
                exporter = new TenantExporter(properties.getEngine().getDialect(), dataMover, exportStorage, application, Clock.systemUTC(),
                        maxBytes, consistency);
                exporter.setPartBytes(environment.getProperty("onevour.tenant.export.part-bytes", Long.class, 1024L * 1024 * 1024));
                exporter.setSnapshotMaxBytes(environment.getProperty("onevour.tenant.export.snapshot-max-bytes", Long.class, 256L * 1024 * 1024));
                exporter.setSnapshotMaxDuration(environment.getProperty("onevour.tenant.export.snapshot-max-duration", java.time.Duration.class,
                        java.time.Duration.ofMinutes(5)));
                exporter.setStatementTimeout(environment.getProperty("onevour.tenant.export.statement-timeout", java.time.Duration.class,
                        java.time.Duration.ofMinutes(10)));
                log.info("ekspor tenant: tempat {}, batas {} byte, part {} byte, konsistensi {}", exportStorage, maxBytes, exporter.getPartBytes(),
                        consistency);
            }
            TenantExportService service = new TenantExportService(routing, seeder, exporter, tenantExportStore, tenantExportExecutor,
                    files.getIfAvailable(), Clock.systemUTC());
            service.setSizes(sizes.getIfAvailable());
            service.setMaxDuration(environment.getProperty("onevour.tenant.export.max-duration", java.time.Duration.class, java.time.Duration.ofHours(3)));
            if (exporter != null) service.schedule(tenantExportQueue, java.time.Duration.ofSeconds(30));
            purges.ifAvailable(p -> p.setExports(service));
            return service;
        }

        static TenantExportStorage exportStorage(ObjectProvider<TenantExportStorage> storage, ObjectProvider<TenantArchiveStorage> archive,
                                                 Environment environment) {
            for (TenantExportStorage own : (Iterable<TenantExportStorage>) storage.orderedStream()::iterator) {
                if (own.usable()) return own;
            }
            String localDir = environment.getProperty("onevour.tenant.export.local-dir");
            if (localDir != null && !localDir.trim().isEmpty()) return new LocalExportStorage(java.nio.file.Paths.get(localDir.trim()));
            TenantArchiveStorage bucket = archive.getIfAvailable();
            if (bucket != null) return new com.onevour.core.oniv.tenant.export.ArchiveBackedExportStorage(bucket);
            String archiveDir = environment.getProperty("onevour.tenant.archive.local-dir");
            if (archiveDir != null && !archiveDir.trim().isEmpty()) return new LocalExportStorage(java.nio.file.Paths.get(archiveDir.trim()));
            return null;
        }
    }

    /**
     * arsip tenant sebelum purge (wajib di prod): aktif bila onevour.tenant.archive.enabled=true. Storage = bean
     * {@link TenantArchiveStorage} aplikasi (bucket arsip) atau folder onevour.tenant.archive.local-dir; kunci = bean
     * {@link ArchiveKeys} atau Vault transit (onevour.tenant.archive.transit-mount / transit-key, baku transit /
     * oniv-archive). Arsip dihapus otomatis setelah onevour.tenant.archive.retention-days (baku 30).
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication
    @ConditionalOnBean({TenantSchema.class, TenantSeeder.class})
    @ConditionalOnProperty(prefix = "onevour.tenant.archive", name = "enabled", havingValue = "true")
    public static class Archive {

        @Bean
        public ArchiveStore tenantArchiveStore(HikariDataSource mainDataSource) {
            return new ArchiveStore(mainDataSource);
        }

        @Bean
        public TenantArchiver tenantArchiver(ObjectProvider<TenantDataMover> mover, TenantDatabaseProperties properties,
                                             ObjectProvider<TenantArchiveStorage> storage, ObjectProvider<ArchiveKeys> keys,
                                             ObjectProvider<org.springframework.vault.core.VaultOperations> vault,
                                             ArchiveStore tenantArchiveStore, Environment environment) {
            TenantDataMover dataMover = mover.getIfAvailable(() -> new TenantDataMover() {
            });
            String localDir = environment.getProperty("onevour.tenant.archive.local-dir");
            TenantArchiveStorage archiveStorage = storage.getIfAvailable(() -> {
                if (localDir == null || localDir.trim().isEmpty()) {
                    throw new IllegalStateException("arsip tenant aktif tetapi tidak ada TenantArchiveStorage atau onevour.tenant.archive.local-dir");
                }
                return new LocalArchiveStorage(java.nio.file.Paths.get(localDir.trim()));
            });
            ArchiveKeys archiveKeys = keys.getIfAvailable(() -> {
                org.springframework.vault.core.VaultOperations operations = vault.getIfAvailable();
                if (operations == null) throw new IllegalStateException("arsip tenant aktif tetapi tidak ada ArchiveKeys / Vault");
                return new VaultTransitArchiveKeys(operations, environment.getProperty("onevour.tenant.archive.transit-mount", "transit"),
                        environment.getProperty("onevour.tenant.archive.transit-key", "oniv-archive"));
            });
            int days = environment.getProperty("onevour.tenant.archive.retention-days", Integer.class, 30);
            return new TenantArchiver(properties.getEngine().getDialect(), dataMover, archiveStorage, archiveKeys, tenantArchiveStore,
                    environment.getProperty("onevour.registry.application"), java.time.Duration.ofDays(days), Clock.systemUTC());
        }

        @Bean
        public TenantArchiveRestoreService tenantArchiveRestoreService(TenantRouting routing, TenantArchiver tenantArchiver,
                                                                       ObjectProvider<TenantFileStore> files) {
            return new TenantArchiveRestoreService(routing, tenantArchiver, files.getIfAvailable());
        }

        /** arsip lewat masa simpan dihapus; dicek tiap jam */
        @Bean(destroyMethod = "shutdownNow")
        public ScheduledExecutorService tenantArchiveExpiry(ArchiveStore tenantArchiveStore, ObjectProvider<TenantArchiveStorage> storage,
                                                            TenantArchiver tenantArchiver) {
            ArchiveExpiry expiry = new ArchiveExpiry(tenantArchiveStore, tenantArchiver.getStorage(), Clock.systemUTC());
            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "tenant-archive-expiry");
                thread.setDaemon(true);
                return thread;
            });
            scheduler.scheduleWithFixedDelay(expiry, 5, 60, TimeUnit.MINUTES);
            return scheduler;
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
        public FilePurgeWorker tenantFilePurgeWorker(FilePurgeQueue tenantFilePurgeQueue, TenantFileStore store,
                                                     ObjectProvider<TenantArchiver> archiver) {
            return new FilePurgeWorker(tenantFilePurgeQueue, store, Clock.systemUTC(), archiver.getIfAvailable());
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
                                                        TenantDatabaseProperties properties,
                                                        ObjectProvider<TenantDataMover> mover) {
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
                checkTenantIndexes(routing, mover.getIfAvailable(), properties);
            };
        }

        @Bean
        public ProvisioningController provisioningController(@Value("${app.provisioning.key:}") String key,
                                                             @Value("${server.servlet.context-path:}") String contextPath,
                                                             TenantProvisioningService service, TenantMoveService moves,
                                                             TenantPurgeService purges,
                                                             ObjectProvider<TenantSizeService> sizes,
                                                             ObjectProvider<TenantArchiveRestoreService> restores,
                                                             ObjectProvider<TenantExportService> exports) {
            if (ProvisioningPath.mappingFor(contextPath) == null) {
                throw new IllegalStateException("server.servlet.context-path harus kosong atau /api supaya provisioning di "
                        + ProvisioningPath.URL + " (sekarang '" + contextPath + "')");
            }
            return new ProvisioningController(new ProvisioningKeyGuard(key), service, moves, purges, sizes.getIfAvailable(),
                    restores.getIfAvailable(), exports.getIfAvailable());
        }
    }

    /**
     * tabel PURGE tanpa indeks tenant = hapus / arsip / pindah DB memindai seluruh tabel per batch: dicatat WARN saat start,
     * satu tenant wakil per database. Aplikasi tanpa PURGE dilewati.
     */
    static void checkTenantIndexes(TenantRouting routing, TenantDataMover mover, TenantDatabaseProperties properties) {
        if (mover == null) return;
        for (RoutedTenant tenant : routing.databases().values()) {
            try (java.sql.Connection connection = routing.dataSource(tenant).getConnection()) {
                java.util.List<String> problems = TenantContext.call(tenant.getTenantKey(), () -> {
                    try {
                        boolean auto = connection.getAutoCommit();
                        connection.setAutoCommit(false);
                        try {
                            mover.prepare(connection);
                            return TenantTables.missingTenantIndex(connection, mover.tables(connection, tenant, MovePurpose.PURGE));
                        } finally {
                            connection.rollback();
                            connection.setAutoCommit(auto);
                        }
                    } catch (java.sql.SQLException e) {
                        throw new IllegalStateException(e.getMessage(), e);
                    }
                });
                for (String problem : problems) log.warn("indeks tenant kurang (database {}): {}", tenant.getPlacement().poolKey(), problem);
            } catch (com.onevour.core.oniv.tenant.provisioning.NotSupportedException e) {
                return;
            } catch (java.sql.SQLException | RuntimeException e) {
                log.warn("cek indeks tenant {} dilewati: {}", tenant.getTenantKey(), e.getMessage());
            }
        }
    }
}
