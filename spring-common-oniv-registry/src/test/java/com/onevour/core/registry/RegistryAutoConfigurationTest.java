package com.onevour.core.registry;

import com.onevour.core.registry.model.RegistryTenant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class RegistryAutoConfigurationTest {

    @TempDir
    Path dir;

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RegistryAutoConfiguration.class));

    @Test
    void shouldCreateNothingWhenDisabled() {
        // Act + Assert
        runner.run(context -> assertThat(context).doesNotHaveBean(TenantCache.class));
    }

    @Test
    void shouldStartFromSnapshotWhenRegistryUnreachable() {
        // Arrange
        Path file = dir.resolve("snapshot.json");
        RegistryTenant tenant = new RegistryTenant();
        tenant.setTenantKey("99-JKT003");
        new TenantSnapshot(file, "SALESMAN").write(List.of(tenant), 0L);

        // Act + Assert
        runner.withPropertyValues("onevour.registry.enabled=true", "onevour.registry.url=http://127.0.0.1:1",
                        "onevour.registry.key=k", "onevour.registry.application=SALESMAN",
                        "onevour.registry.snapshot-file=" + file, "onevour.registry.refresh-interval=0")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    TenantCache cache = context.getBean(TenantCache.class);
                    assertThat(cache.isFromSnapshot()).isTrue();
                    assertThat(cache.find("99-JKT003")).isPresent();
                });
    }

    @Test
    void shouldFailContextWhenRegistryUnreachableAndNoSnapshot() {
        // Act + Assert
        runner.withPropertyValues("onevour.registry.enabled=true", "onevour.registry.url=http://127.0.0.1:1",
                        "onevour.registry.key=k", "onevour.registry.application=SALESMAN",
                        "onevour.registry.snapshot-file=" + dir.resolve("none.json"))
                .run(context -> assertThat(context).hasFailed());
    }
}
