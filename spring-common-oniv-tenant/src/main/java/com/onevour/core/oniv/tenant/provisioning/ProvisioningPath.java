package com.onevour.core.oniv.tenant.provisioning;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Collections;

/**
 * URL provisioning wajib /api/internal/provisioning di semua aplikasi. Aplikasi dengan context-path /api memetakan
 * /internal/provisioning, aplikasi tanpa context-path (controller-nya sendiri sudah diawali /api) memetakan
 * /api/internal/provisioning. Context-path lain ditolak saat start. Nilainya dihitung, tidak disetel aplikasi.
 */
public class ProvisioningPath implements EnvironmentPostProcessor {

    public static final String PROPERTY = "oniv.tenant.provisioning.path";

    public static final String URL = "/api/internal/provisioning";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String contextPath = environment.getProperty("server.servlet.context-path", "");
        environment.getPropertySources().addFirst(new MapPropertySource("oniv-tenant-provisioning-path",
                Collections.singletonMap(PROPERTY, mappingFor(contextPath))));
    }

    /** path controller untuk context-path itu; null bila context-path tidak diizinkan */
    public static String mappingFor(String contextPath) {
        String path = contextPath == null ? "" : contextPath.trim();
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (path.isEmpty()) return URL;
        if ("/api".equals(path)) return URL.substring("/api".length());
        return null;
    }
}
