package com.onevour.core.registry;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

import java.nio.file.Paths;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Aktif bila onevour.registry.enabled=true. Menyediakan RegistryClient dan TenantCache yang sudah dimuat saat start
 * (registry atau snapshot), plus delta refresh berkala di thread sendiri (tanpa @EnableScheduling).
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "onevour.registry", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(RegistryProperties.class)
public class RegistryAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public RegistryClient registryClient(RegistryProperties properties) {
        return new RegistryClient(properties);
    }

    @Bean
    @ConditionalOnMissingBean
    public TenantCache tenantCache(RegistryClient client, RegistryProperties properties) {
        TenantSnapshot snapshot = null;
        if (StringUtils.hasText(properties.getSnapshotFile())) {
            snapshot = new TenantSnapshot(Paths.get(properties.getSnapshotFile()), properties.getApplication());
        }
        TenantCache cache = new TenantCache(client, snapshot, properties.getRefreshOverlap(), properties.getPageSize());
        cache.start();
        return cache;
    }

    @Bean
    public TenantCacheRefresher tenantCacheRefresher(TenantCache cache, RegistryProperties properties) {
        return new TenantCacheRefresher(cache, properties.getRefreshInterval());
    }

    /**
     * jadwal delta refresh; berhenti bersama context
     */
    public static class TenantCacheRefresher implements DisposableBean {

        private final ScheduledExecutorService scheduler;

        public TenantCacheRefresher(TenantCache cache, Duration interval) {
            boolean off = interval.isZero() || interval.isNegative();
            if (off) {
                this.scheduler = null;
                log.info("refresh registry mati (refresh-interval 0)");
                return;
            }
            this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "registry-refresh");
                thread.setDaemon(true);
                return thread;
            });
            long millis = interval.toMillis();
            scheduler.scheduleWithFixedDelay(cache::refresh, millis, millis, TimeUnit.MILLISECONDS);
        }

        @Override
        public void destroy() {
            if (scheduler != null) {
                scheduler.shutdownNow();
            }
        }
    }
}
