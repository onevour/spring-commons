package com.onevour.core.jpa.crypto.config;

import com.onevour.core.jpa.crypto.BlindIndexKeyProvider;
import com.onevour.core.jpa.crypto.FieldEncryptException;
import com.onevour.core.jpa.crypto.FieldEncryptor;
import com.onevour.core.jpa.crypto.FieldKeyResolver;
import com.onevour.core.jpa.crypto.LegacyFieldFormat;
import com.onevour.core.jpa.crypto.SingleKeyFieldKeyResolver;
import com.onevour.core.jpa.crypto.hibernate.FieldEncryptIntegrator;
import org.hibernate.integrator.spi.Integrator;
import org.hibernate.jpa.boot.spi.IntegratorProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernatePropertiesCustomizer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Mendaftarkan {@link FieldEncryptor} dan {@link FieldEncryptIntegrator} ke Hibernate lewat
 * {@code hibernate.integrator_provider} (provider yang sudah ada tetap dipakai).
 */
@AutoConfiguration(before = HibernateJpaAutoConfiguration.class)
@ConditionalOnClass({Integrator.class, HibernatePropertiesCustomizer.class})
@ConditionalOnProperty(prefix = "spring-common.jpa.crypto", name = "enabled", matchIfMissing = true)
@EnableConfigurationProperties(FieldEncryptProperties.class)
public class FieldEncryptAutoConfiguration {

    static final String INTEGRATOR_PROVIDER = "hibernate.integrator_provider";

    @Bean
    @ConditionalOnMissingBean
    public FieldEncryptor fieldEncryptor(FieldEncryptProperties props, ObjectProvider<FieldKeyResolver> resolver,
                                         ObjectProvider<BlindIndexKeyProvider> blindKeys,
                                         ObjectProvider<LegacyFieldFormat> legacy) {
        List<LegacyFieldFormat> formats = legacy.orderedStream().collect(Collectors.toList());
        FieldKeyResolver keys = resolver.getIfAvailable();
        if (keys == null) {
            String key = props.getKey();
            if (key == null || key.trim().isEmpty()) return FieldEncryptor.unconfigured(formats);
            byte[] raw;
            try {
                raw = Base64.getDecoder().decode(key.trim());
            } catch (IllegalArgumentException e) {
                throw new FieldEncryptException("spring-common.jpa.crypto.key bukan base64 yang valid");
            }
            keys = new SingleKeyFieldKeyResolver(props.getKeyId(), raw);
            java.util.Arrays.fill(raw, (byte) 0);
        }
        BlindIndexKeyProvider blind = blindKeys.getIfAvailable();
        if (blind == null && keys instanceof BlindIndexKeyProvider) blind = (BlindIndexKeyProvider) keys;
        return new FieldEncryptor(keys, blind, formats);
    }

    @Bean
    public HibernatePropertiesCustomizer fieldEncryptHibernateCustomizer(ObjectProvider<FieldEncryptor> encryptor,
                                                                         FieldEncryptProperties props) {
        return properties -> {
            Object existing = properties.get(INTEGRATOR_PROVIDER);
            FieldEncryptIntegrator integrator = new FieldEncryptIntegrator(encryptor::getObject, props.isRequireEnhancement());
            properties.put(INTEGRATOR_PROVIDER, (IntegratorProvider) () -> {
                List<Integrator> all = new ArrayList<>();
                if (existing instanceof IntegratorProvider) all.addAll(((IntegratorProvider) existing).getIntegrators());
                all.add(integrator);
                return all;
            });
        };
    }
}
