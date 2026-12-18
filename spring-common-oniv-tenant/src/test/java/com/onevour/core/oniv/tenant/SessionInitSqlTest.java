package com.onevour.core.oniv.tenant;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SessionInitSqlTest {

    @Test
    void shouldRunOnlyTheDialectSqlWhenTheAppAddsNothing() {
        assertThat(TenantPools.sessionInitSql(Engine.POSTGRESQL, null)).isEqualTo("SET TIME ZONE 'UTC'");
        assertThat(TenantPools.sessionInitSql(Engine.POSTGRESQL, "  ")).isEqualTo("SET TIME ZONE 'UTC'");
    }

    @Test
    void shouldRunTheAppSqlAfterTheDialectSqlOnEveryNewConnection() {
        // Arrange: HR app_now() reads the session setting app.time_zone
        String app = "SET app.time_zone = 'Asia/Jakarta'";

        // Act
        String sql = TenantPools.sessionInitSql(Engine.POSTGRESQL, app);

        // Assert
        assertThat(sql).isEqualTo("SET TIME ZONE 'UTC'; SET app.time_zone = 'Asia/Jakarta'");
    }
}
