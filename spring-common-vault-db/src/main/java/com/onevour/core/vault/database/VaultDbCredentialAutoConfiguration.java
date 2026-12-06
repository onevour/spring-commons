package com.onevour.core.vault.database;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.lease.SecretLeaseContainer;

/**
 * Aktif bila onevour.vault.database.enabled=true. Menyediakan VaultDbCredentials dan, bila main-role diisi, memasang
 * kredensial role itu ke DataSource utama sebelum dipakai (termasuk oleh Flyway). spring.cloud.vault.database harus
 * dimatikan agar tidak ada user kedua.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass({VaultOperations.class, HikariDataSource.class})
@ConditionalOnProperty(prefix = "onevour.vault.database", name = "enabled", havingValue = "true")
@EnableConfigurationProperties(VaultDbCredentialProperties.class)
public class VaultDbCredentialAutoConfiguration {

    @Bean(destroyMethod = "close")
    public VaultDbCredentials vaultDbCredentials(VaultOperations vault, ObjectProvider<SecretLeaseContainer> leases,
                                                 VaultDbCredentialProperties properties) {
        return new VaultDbCredentials(vault, leases.getIfAvailable(), properties.getBackend(), properties::modeOf,
                properties.getPoll(), properties.getGrace(), properties.getWait());
    }

    @Bean
    public static BeanPostProcessor vaultDbCredentialMainDataSource(ObjectProvider<VaultDbCredentials> credentials,
                                                                    ObjectProvider<VaultDbCredentialProperties> properties) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (!(bean instanceof HikariDataSource)) return bean;
                VaultDbCredentialProperties config = properties.getObject();
                if (!StringUtils.hasText(config.getMainRole()) || !config.getMainBean().equals(beanName)) return bean;
                credentials.getObject().bind(config.getMainRole(), (HikariDataSource) bean);
                return bean;
            }
        };
    }
}
