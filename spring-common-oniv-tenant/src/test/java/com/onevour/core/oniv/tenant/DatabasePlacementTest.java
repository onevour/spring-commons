package com.onevour.core.oniv.tenant;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class DatabasePlacementTest {

    private static Map<String, Object> block(String key, String engine, String host, Object port, String tier, String name) {
        Map<String, Object> database = new LinkedHashMap<>();
        database.put("key", key);
        database.put("engine", engine);
        database.put("host", host);
        database.put("port", port);
        database.put("tier", tier);
        database.put("name", name);
        return database;
    }

    @Test
    void shouldBuildJdbcUrlWhenPayloadIsComplete() {
        // Arrange
        Map<String, Object> database = block("N1-Shared", "mariadb", "mariadb-csa-n1-shared", 3306, "shared", "CSA_Shared");

        // Act
        DatabasePlacement placement = DatabasePlacement.fromPayload(database, Engine.MARIADB);

        // Assert
        assertThat(placement.getNodeKey()).isEqualTo("n1-shared");
        assertThat(placement.getSentKey()).isEqualTo("N1-Shared");
        assertThat(placement.getName()).isEqualTo("csa_shared");
        assertThat(placement.getTier()).isEqualTo(Tier.SHARED);
        assertThat(placement.jdbcUrl()).isEqualTo("jdbc:mariadb://mariadb-csa-n1-shared:3306/csa_shared?useUnicode=true&characterEncoding=UTF-8&assureReadOnly=true");
        assertThat(placement.node().getSharedDatabase()).isEqualTo("csa_shared");
    }

    @Test
    void shouldUseEngineDefaultPortAndAppEngineWhenPayloadOmitsThem() {
        // Act
        DatabasePlacement placement = DatabasePlacement.fromPayload(block("pg-1", null, "postgres-1", null, "DEDICATED", "erp_t1"), Engine.POSTGRESQL);

        // Assert
        assertThat(placement.getPort()).isEqualTo(5432);
        assertThat(placement.jdbcUrl()).isEqualTo("jdbc:postgresql://postgres-1:5432/erp_t1");
        assertThat(placement.node().getSharedDatabase()).isNull();
    }

    @Test
    void shouldRefuseNodeOfAnotherEngine() {
        // Act
        TenantDatabaseException e = catchThrowableOfType(() -> DatabasePlacement.fromPayload(
                block("pg-1", "postgresql", "postgres-1", 5432, "SHARED", "x"), Engine.MARIADB), TenantDatabaseException.class);

        // Assert
        assertThat(e.getStatus()).isEqualTo(422);
    }

    @Test
    void shouldRefuseUnsafeNameHostAndKey() {
        assertThat(status(block("n1", "mariadb", "h", 3306, "SHARED", "bad-name"))).isEqualTo(400);
        assertThat(status(block("n1", "mariadb", "h;rm", 3306, "SHARED", "ok"))).isEqualTo(400);
        assertThat(status(block("n 1", "mariadb", "h", 3306, "SHARED", "ok"))).isEqualTo(400);
        assertThat(status(block("n1", "mariadb", "h", 70000, "SHARED", "ok"))).isEqualTo(400);
        assertThat(status(block("n1", "mariadb", null, 3306, "SHARED", "ok"))).isEqualTo(400);
        assertThat(status(block("n1", "mariadb", "h", 3306, "ENTERPRISE", "ok"))).isEqualTo(422);
    }

    @Test
    void shouldRefuseMissingBlock() {
        TenantDatabaseException e = catchThrowableOfType(() -> DatabasePlacement.fromPayload(null, Engine.MARIADB), TenantDatabaseException.class);
        assertThat(e.getStatus()).isEqualTo(400);
    }

    private static int status(Map<String, Object> database) {
        return catchThrowableOfType(() -> DatabasePlacement.fromPayload(database, Engine.MARIADB), TenantDatabaseException.class).getStatus();
    }
}
