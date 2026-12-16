package com.onevour.core.oniv.tenant.dialect;

import com.onevour.core.oniv.tenant.Engine;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class DatabaseDialectTest {

    @Test
    void shouldMakeTenantDatabaseOwnedByRuntimeUserWhenPostgres() {
        // Act
        DatabaseDialect dialect = Engine.POSTGRESQL.getDialect();

        // Assert
        assertThat(dialect.createDatabase("erp_t1", "v-sds-desktop-api-n1"))
                .containsExactly("CREATE DATABASE \"erp_t1\" OWNER \"v-sds-desktop-api-n1\" ENCODING 'UTF8'",
                        "REVOKE ALL ON DATABASE \"erp_t1\" FROM PUBLIC");
        assertThat(dialect.serverUrl("pg", 5432)).isEqualTo("jdbc:postgresql://pg:5432/postgres");
    }

    @Test
    void shouldOnlyCreateDatabaseWhenMariaDbBecauseRuntimeUserHasPatternGrant() {
        // Act
        DatabaseDialect dialect = Engine.MARIADB.getDialect();

        // Assert
        assertThat(dialect.createDatabase("csa_shared", "csa_express_api_n1"))
                .containsExactly("CREATE DATABASE IF NOT EXISTS `csa_shared` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
    }

    @Test
    void shouldRefuseUnsafeNamesBeforeBuildingSql() {
        DatabaseDialect dialect = Engine.MARIADB.getDialect();
        assertThatThrownBy(() -> dialect.createDatabase("x`; --", "u")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dialect.createDatabase("ok", "u'@'%")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Engine.POSTGRESQL.getDialect().createDatabase("ok", "u\"x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> dialect.jdbcUrl("h", 1, "Bad")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldParseEngineAliasesAndRefuseOthers() {
        assertThat(Engine.parse("mysql")).isEqualTo(Engine.MARIADB);
        assertThat(Engine.parse("Postgres")).isEqualTo(Engine.POSTGRESQL);
        assertThat(catchThrowableOfType(() -> Engine.parse("oracle"), TenantDatabaseException.class).getStatus()).isEqualTo(422);
    }
}
