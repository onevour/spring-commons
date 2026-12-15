package com.onevour.core.registry.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class RegistryDatabaseTest {

    private static RegistryDatabase database(String dbKey, String host, int port) {
        RegistryNode node = new RegistryNode();
        node.setEngine(RegistryNode.POSTGRESQL);
        node.setHost(host);
        node.setPort(port);
        RegistryDatabase database = new RegistryDatabase();
        database.setDbKey(dbKey);
        database.setDatabaseName("oniv_" + dbKey);
        database.setNode(node);
        return database;
    }

    @Test
    void shouldBuildJdbcUrlFromNode() {
        // Act
        String url = database("shared1", "postgres-16-n1-shared", 5432).jdbcUrl();

        // Assert
        assertThat(url).isEqualTo("jdbc:postgresql://postgres-16-n1-shared:5432/oniv_shared1");
    }

    @Test
    void shouldThrowWhenNodeMissing() {
        // Arrange
        RegistryDatabase database = new RegistryDatabase();
        database.setDbKey("x");

        // Act
        Throwable thrown = catchThrowable(database::jdbcUrl);

        // Assert
        assertThat(thrown).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void shouldBeSamePlacementWhenKeyNameAndAddressEqual() {
        // Act + Assert
        assertThat(database("a", "h1", 5432).samePlacement(database("a", "h1", 5432))).isTrue();
    }

    @Test
    void shouldNotBeSamePlacementWhenNodeMoved() {
        // Act + Assert
        assertThat(database("a", "h1", 5432).samePlacement(database("a", "h2", 5432))).isFalse();
        assertThat(database("a", "h1", 5432).samePlacement(database("b", "h1", 5432))).isFalse();
        assertThat(database("a", "h1", 5432).samePlacement(null)).isFalse();
    }
}
