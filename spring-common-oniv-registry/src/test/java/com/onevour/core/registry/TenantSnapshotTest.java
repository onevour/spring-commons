package com.onevour.core.registry;

import com.onevour.core.registry.model.RegistryTenant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class TenantSnapshotTest {

    @TempDir
    Path dir;

    @Test
    void shouldReadBackTenantsAndWatermarkWhenWritten() {
        // Arrange
        TenantSnapshot snapshot = new TenantSnapshot(dir.resolve("sub/snapshot.json"), "SALESMAN");
        RegistryTenant tenant = new RegistryTenant();
        tenant.setTenantKey("99-JKT003");
        tenant.setModifiedDate(500L);

        // Act
        snapshot.write(List.of(tenant), 500L);
        Optional<TenantSnapshot.Content> content = snapshot.read();

        // Assert
        assertThat(content).isPresent();
        assertThat(content.get().getWatermark()).isEqualTo(500L);
        assertThat(content.get().getTenants()).extracting(RegistryTenant::getTenantKey).containsExactly("99-JKT003");
    }

    @Test
    void shouldIgnoreSnapshotWhenItBelongsToOtherApplication() {
        // Arrange
        Path file = dir.resolve("snapshot.json");
        new TenantSnapshot(file, "CSA").write(List.of(), 0L);

        // Act
        Optional<TenantSnapshot.Content> content = new TenantSnapshot(file, "SALESMAN").read();

        // Assert
        assertThat(content).isEmpty();
    }

    @Test
    void shouldReturnEmptyWhenFileBroken() throws IOException {
        // Arrange
        Path file = dir.resolve("snapshot.json");
        Files.writeString(file, "{rusak");

        // Act
        Optional<TenantSnapshot.Content> content = new TenantSnapshot(file, "SALESMAN").read();

        // Assert
        assertThat(content).isEmpty();
    }

    @Test
    void shouldReturnEmptyWhenFileMissing() {
        // Act
        Optional<TenantSnapshot.Content> content = new TenantSnapshot(dir.resolve("none.json"), "SALESMAN").read();

        // Assert
        assertThat(content).isEmpty();
    }
}
