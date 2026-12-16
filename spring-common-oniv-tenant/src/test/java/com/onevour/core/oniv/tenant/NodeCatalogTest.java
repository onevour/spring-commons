package com.onevour.core.oniv.tenant;

import com.onevour.core.registry.model.RegistryNode;
import com.onevour.core.vault.database.DbCredential;
import com.onevour.core.vault.database.VaultDbCredentials;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NodeCatalogTest {

    private final VaultDbCredentials vault = mock(VaultDbCredentials.class);

    private NodeCatalog catalog() {
        return new NodeCatalog(Engine.MARIADB, NodeCredentials.vault(vault, "csa-express-api"));
    }

    private static RegistryNode registryNode(String key, String engine, String host, int port, String tier) {
        RegistryNode node = new RegistryNode();
        node.setNodeKey(key);
        node.setEngine(engine);
        node.setHost(host);
        node.setPort(port);
        node.setTier(tier);
        return node;
    }

    @Test
    void shouldUseNodeRolesWhenNodeIsNotMain() {
        // Arrange
        NodeCatalog catalog = catalog();
        catalog.setMain(new Node("mariadb-sds", Engine.MARIADB, "mariadb-sds", 3306, Tier.SHARED, null));
        DbCredential runtime = new DbCredential("u", "p", Duration.ofHours(1));
        DbCredential provisioner = new DbCredential("prov", "p", Duration.ofHours(1));
        when(vault.credential("csa-express-api-n1-shared")).thenReturn(runtime);
        when(vault.credential("csa-express-api-provisioner-n1-shared")).thenReturn(provisioner);
        catalog.learn(registryNode("n1-shared", "mariadb", "mariadb-csa-n1-shared", 3306, "SHARED"));

        // Act + Assert
        assertThat(catalog.runtime("N1-SHARED")).isSameAs(runtime);
        assertThat(catalog.provisioner("n1-shared")).isSameAs(provisioner);
        assertThat(catalog.require("n1-shared").serverUrl()).isEqualTo("jdbc:mariadb://mariadb-csa-n1-shared:3306/?useUnicode=true&characterEncoding=UTF-8&assureReadOnly=true");
    }

    @Test
    void shouldUseBaseRolesWhenNodeIsMain() {
        // Arrange
        NodeCatalog catalog = catalog();
        catalog.setMain(new Node("mariadb-sds", Engine.MARIADB, "mariadb-sds", 3306, Tier.SHARED, null));
        DbCredential runtime = new DbCredential("u", "p", Duration.ofHours(1));
        when(vault.credential("csa-express-api")).thenReturn(runtime);

        // Act + Assert
        assertThat(catalog.isMain("MARIADB-SDS")).isTrue();
        assertThat(catalog.runtime("mariadb-sds")).isSameAs(runtime);
    }

    @Test
    void shouldIgnoreRegistryNodeOfAnotherEngine() {
        // Act
        NodeCatalog catalog = catalog();

        // Assert
        assertThat(catalog.learn(registryNode("pg-1", "postgresql", "postgres-1", 5432, "SHARED"))).isEmpty();
        assertThat(catalog.find("pg-1")).isEmpty();
    }

    @Test
    void shouldKeepSharedDatabaseWhenRegistryRefreshesAddress() {
        // Arrange
        NodeCatalog catalog = catalog();
        catalog.learn(new Node("n1-shared", Engine.MARIADB, "old-host", 3306, Tier.SHARED, "csa_shared"));

        // Act
        catalog.learn(registryNode("n1-shared", "mariadb", "new-host", 3307, "SHARED"));

        // Assert
        Node node = catalog.require("n1-shared");
        assertThat(node.getHost()).isEqualTo("new-host");
        assertThat(node.getPort()).isEqualTo(3307);
        assertThat(node.getSharedDatabase()).isEqualTo("csa_shared");
    }

    @Test
    void shouldRefuseUnknownNode() {
        TenantDatabaseException e = catchThrowableOfType(() -> catalog().require("nowhere"), TenantDatabaseException.class);
        assertThat(e.getStatus()).isEqualTo(422);
    }

    @Test
    void shouldUseOneLocalUserForEveryNode() {
        // Arrange
        NodeCatalog catalog = new NodeCatalog(Engine.POSTGRESQL, NodeCredentials.local("dev", "dev"));

        // Act + Assert
        assertThat(catalog.runtime("any").getUsername()).isEqualTo("dev");
        assertThat(catalog.provisioner("other").getUsername()).isEqualTo("dev");
    }
}
