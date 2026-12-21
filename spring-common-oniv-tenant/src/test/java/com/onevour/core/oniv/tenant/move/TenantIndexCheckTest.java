package com.onevour.core.oniv.tenant.move;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** tabel tenant tanpa indeks kolom tenant dilaporkan (hapus / arsip per batch akan memindai seluruh tabel) */
class TenantIndexCheckTest {

    @Test
    void shouldReportTablesWithoutTenantIndexOrWithSubqueryFilter() throws Exception {
        // Arrange
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection c = db.getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE \"indexed\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" VARCHAR(20))");
            s.execute("CREATE INDEX \"ix_indexed_company\" ON \"indexed\" (\"company_id\", \"id\")");
            s.execute("CREATE TABLE \"keyed\" (\"company_id\" VARCHAR(20), \"code\" VARCHAR(20), PRIMARY KEY (\"company_id\", \"code\"))");
            s.execute("CREATE TABLE \"bare\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" VARCHAR(20))");
            s.execute("CREATE TABLE \"second\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" VARCHAR(20))");
            s.execute("CREATE INDEX \"ix_second\" ON \"second\" (\"id\", \"company_id\")");
            s.execute("CREATE TABLE \"joined\" (\"id\" BIGINT PRIMARY KEY, \"batch_id\" BIGINT)");
        }
        List<TenantTable> tables = Arrays.asList(
                TenantTable.rows("indexed", "\"company_id\" = ?", "S001"),
                TenantTable.rows("keyed", "company_id IN (?)", "S001"),
                TenantTable.rows("bare", "company_id = ?", "S001"),
                TenantTable.rows("second", "company_id = ?", "S001"),
                TenantTable.rows("joined", "batch_id IN (SELECT id FROM batch WHERE company_id = ?)", "S001"),
                TenantTable.all("region"));

        // Act
        List<String> problems;
        try (Connection c = db.getConnection()) {
            problems = TenantTables.missingTenantIndex(c, tables);
        }

        // Assert: indeks dengan company_id bukan kolom pertama tidak membantu; subquery tidak bisa dicek
        assertThat(problems).hasSize(3);
        assertThat(problems.get(0)).startsWith("bare:");
        assertThat(problems.get(1)).startsWith("second:");
        assertThat(problems.get(2)).startsWith("joined:");
    }
}
