package com.onevour.core.oniv.tenant;

import com.onevour.core.registry.RegistryClient;
import com.onevour.core.registry.model.RegistryDatabase;
import com.onevour.core.registry.model.RegistryNode;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MainDatabaseTest {

    private final RegistryClient client = mock(RegistryClient.class);

    private static TenantDatabaseProperties properties(Engine engine, String localUrl) {
        TenantDatabaseProperties properties = new TenantDatabaseProperties();
        properties.setEngine(engine);
        properties.getLocal().setUrl(localUrl);
        return properties;
    }

    @Test
    void shouldReadMainDatabaseFromRegistryWhenNotLocal() {
        // Arrange
        RegistryNode node = new RegistryNode();
        node.setNodeKey("pg-main");
        node.setEngine("postgresql");
        node.setHost("postgres-sds");
        node.setPort(5432);
        node.setTier("SHARED");
        RegistryDatabase database = new RegistryDatabase();
        database.setDatabaseName("sds_desktop");
        database.setNode(node);
        database.setMain(true);
        when(client.mainDatabase()).thenReturn(Optional.of(database));

        // Act
        MainDatabase main = MainDatabase.resolve(properties(Engine.POSTGRESQL, null), client, false);

        // Assert
        assertThat(main.jdbcUrl()).isEqualTo("jdbc:postgresql://postgres-sds:5432/sds_desktop");
        assertThat(main.node().getKey()).isEqualTo("pg-main");
        assertThat(main.isLocal()).isFalse();
    }

    @Test
    void shouldRefuseStartWhenRegistryHasNoMainDatabase() {
        when(client.mainDatabase()).thenReturn(Optional.empty());
        assertThatThrownBy(() -> MainDatabase.resolve(properties(Engine.MARIADB, null), client, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("is_main");
    }

    @Test
    void shouldUseLocalUrlOnlyInLocalProfile() {
        // Act
        MainDatabase main = MainDatabase.resolve(properties(Engine.MARIADB, "jdbc:mariadb://localhost/csa_local?x=1"), null, true);

        // Assert
        assertThat(main.isLocal()).isTrue();
        assertThat(main.getPlacement().getPort()).isEqualTo(3306);
        assertThat(main.getPlacement().getName()).isEqualTo("csa_local");
        assertThatThrownBy(() -> MainDatabase.resolve(properties(Engine.MARIADB, "jdbc:mariadb://localhost/csa_local"), client, false))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("profil local");
    }

    @Test
    void shouldRefuseLocalUrlOfAnotherEngine() {
        assertThatThrownBy(() -> MainDatabase.resolve(properties(Engine.MARIADB, "jdbc:postgresql://localhost:5432/x"), null, true))
                .isInstanceOf(IllegalStateException.class);
    }
}
