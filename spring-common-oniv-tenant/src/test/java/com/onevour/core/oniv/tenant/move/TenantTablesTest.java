package com.onevour.core.oniv.tenant.move;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** tabel milik library (catatan pindah DB) bukan data tenant, jadi tidak pernah ikut daftar tabel aplikasi */
class TenantTablesTest {

    @Test
    void columnsLeavesOutLibraryTables() throws SQLException {
        JdbcDataSource database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        try (Connection connection = database.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(JdbcMoveStore.DDL);
            statement.execute("CREATE TABLE hr_employee (employee_id BIGINT PRIMARY KEY, company_id BIGINT)");

            assertThat(TenantTables.columns(connection)).containsOnlyKeys("hr_employee");
            assertThat(TenantTables.withColumns(connection, "tenant_key")).isEmpty();
        }
    }
}
