package com.onevour.core.oniv.tenant.move;

import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.dialect.DatabaseDialect;
import com.onevour.core.oniv.tenant.dialect.MariaDbDialect;
import com.onevour.core.registry.model.RegistryTenant;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** salin / hapus baris tenant per batch di atas H2 (asal dan tujuan database terpisah) */
class TenantRowsTest {

    /** H2: kutip ganda, tanpa perintah sesi khusus */
    static final DatabaseDialect H2 = new MariaDbDialect() {
        @Override
        public String quote(String identifier) {
            return "\"" + DatabaseDialect.requireIdentifier(identifier) + "\"";
        }

        @Override
        public List<String> beforeMove() {
            return new ArrayList<>();
        }

        @Override
        public List<String> afterMove() {
            return new ArrayList<>();
        }

        @Override
        public List<String> batchTimeouts(java.time.Duration statement, java.time.Duration lock) {
            return new ArrayList<>();
        }

        @Override
        public List<String> resetBatchTimeouts() {
            return new ArrayList<>();
        }
    };

    private final DataSource source = database();

    private final DataSource target = database();

    private final AtomicInteger transactions = new AtomicInteger();

    /** aplikasi contoh: tenant = company_id; order bergantung pada parent */
    private final List<TenantTable> copyTables = new ArrayList<>();

    private final List<TenantTable> removeTables = new ArrayList<>();

    private final TenantDataMover mover = new TenantDataMover() {
        @Override
        public List<TenantTable> tables(Connection connection, RoutedTenant tenant, MovePurpose purpose) {
            return purpose == MovePurpose.COPY ? copyTables : removeTables;
        }

        @Override
        public void prepare(Connection connection) {
            transactions.incrementAndGet();
        }
    };

    private final TenantRows rows = new TenantRows(H2, mover);

    private final RoutedTenant tenant = tenant("7");

    @BeforeEach
    void schema() throws SQLException {
        for (DataSource db : Arrays.asList(source, target)) {
            execute(db, "CREATE TABLE \"parent\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" BIGINT, \"name\" VARCHAR(50))",
                    "CREATE TABLE \"child\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" BIGINT, "
                            + "\"parent_id\" BIGINT REFERENCES \"parent\"(\"id\"))",
                    "CREATE TABLE \"log\" (\"id\" BIGINT AUTO_INCREMENT PRIMARY KEY, \"company_id\" BIGINT, \"note\" VARCHAR(20))",
                    "CREATE TABLE \"region\" (\"code\" VARCHAR(10) PRIMARY KEY)",
                    "CREATE TABLE \"session\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" BIGINT)");
        }
        copyTables.addAll(Arrays.asList(
                TenantTable.rows("parent", "\"company_id\" = ?", 7L),
                TenantTable.rows("child", "\"company_id\" = ?", 7L),
                TenantTable.rows("log", "\"company_id\" = ?", 7L).newIds("id"),
                TenantTable.all("region").onlyIfTargetEmpty(),
                TenantTable.rows("session", "\"company_id\" = ?", 7L).removeOnly()));
        removeTables.addAll(Arrays.asList(
                TenantTable.rows("parent", "\"company_id\" = ?", 7L),
                TenantTable.rows("child", "\"company_id\" = ?", 7L),
                TenantTable.rows("log", "\"company_id\" = ?", 7L),
                TenantTable.rows("session", "\"company_id\" = ?", 7L)));
    }

    @Test
    void shouldCopyTenantRowsInBatchesAndLeaveOtherTenantsAlone() throws SQLException {
        // Arrange
        fill(source, 7L, 1203);
        fill(source, 8L, 5);
        execute(source, "INSERT INTO \"region\" VALUES ('JKT')", "INSERT INTO \"session\" VALUES (1, 7)");

        // Act
        long copied = rows.copy(source, target, tenant);

        // Assert
        assertThat(copied).isEqualTo(1203 + 1203 + 1);
        assertThat(count(target, "\"parent\" WHERE \"company_id\" = 7")).isEqualTo(1203);
        assertThat(count(target, "\"child\" WHERE \"company_id\" = 7")).isEqualTo(1203);
        assertThat(count(target, "\"parent\" WHERE \"company_id\" = 8")).isZero();
        assertThat(count(target, "\"region\"")).isEqualTo(1);
        assertThat(count(target, "\"session\"")).isZero();
        // parent 1203 baris = 3 transaksi batch (500, 500, 203), bukan satu transaksi panjang
        assertThat(transactions.get()).isGreaterThan(6);
    }

    @Test
    void shouldGiveNewIdsWhenTableAsksForThem() throws SQLException {
        // Arrange
        execute(source, "INSERT INTO \"log\" (\"id\", \"company_id\", \"note\") VALUES (1, 7, 'a'), (2, 7, 'b')");
        execute(target, "INSERT INTO \"log\" (\"company_id\", \"note\") VALUES (9, 'lain')");

        // Act
        rows.copy(source, target, tenant);

        // Assert
        assertThat(count(target, "\"log\" WHERE \"company_id\" = 7")).isEqualTo(2);
        assertThat(count(target, "\"log\" WHERE \"company_id\" = 9")).isEqualTo(1);
    }

    @Test
    void shouldSkipCatalogWhenTargetAlreadyHasIt() throws SQLException {
        // Arrange
        execute(source, "INSERT INTO \"region\" VALUES ('JKT')");
        execute(target, "INSERT INTO \"region\" VALUES ('BDG')");

        // Act
        rows.copy(source, target, tenant);

        // Assert
        assertThat(count(target, "\"region\"")).isEqualTo(1);
    }

    @Test
    void shouldFailBeforeWritingWhenTargetAlreadyHasTenantRows() throws SQLException {
        // Arrange
        fill(source, 7L, 3);
        execute(target, "INSERT INTO \"parent\" VALUES (999, 7, 'lama')");

        // Act + Assert
        assertThatThrownBy(() -> rows.copy(source, target, tenant))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("parent");
        assertThat(count(target, "\"child\"")).isZero();
        assertThat(count(target, "\"parent\"")).isEqualTo(1);
    }

    @Test
    void shouldRemoveEveryCopiedRowWhenCopyFailsHalfway() throws SQLException {
        // Arrange: id child 1002 sudah dipakai tenant lain di tujuan, salin gagal setelah parent dan dua batch child
        fill(source, 7L, 1203);
        execute(target, "INSERT INTO \"parent\" VALUES (5000, 9, 'lain')", "INSERT INTO \"child\" VALUES (1002, 9, 5000)");

        // Act + Assert
        assertThatThrownBy(() -> rows.copy(source, target, tenant)).isInstanceOf(IllegalStateException.class);
        assertThat(count(target, "\"parent\" WHERE \"company_id\" = 7")).isZero();
        assertThat(count(target, "\"child\" WHERE \"company_id\" = 7")).isZero();
        assertThat(count(target, "\"child\" WHERE \"company_id\" = 9")).isEqualTo(1);
    }

    @Test
    void shouldRemoveChildrenBeforeParentsAndKeepOtherTenants() throws SQLException {
        // Arrange
        fill(source, 7L, 10);
        fill(source, 8L, 2);
        execute(source, "INSERT INTO \"session\" VALUES (1, 7)");

        // Act
        long removed = rows.remove(source, tenant);

        // Assert
        assertThat(removed).isEqualTo(10 + 10 + 1);
        assertThat(count(source, "\"parent\" WHERE \"company_id\" = 7")).isZero();
        assertThat(count(source, "\"session\"")).isZero();
        assertThat(count(source, "\"parent\" WHERE \"company_id\" = 8")).isEqualTo(2);
    }

    @Test
    void shouldPurgeTenantRowsPerTableChildrenFirstAndKeepOtherTenants() throws SQLException {
        // Arrange
        fill(source, 7L, 3);
        fill(source, 8L, 2);

        // Act
        java.util.Map<String, Long> deleted = rows.purge(source, tenant);
        java.util.Map<String, Long> again = rows.purge(source, tenant);

        // Assert: urut hapus anak dulu, tenant lain utuh, diulang = 0 baris
        assertThat(deleted).containsExactly(org.assertj.core.api.Assertions.entry("session", 0L),
                org.assertj.core.api.Assertions.entry("log", 0L), org.assertj.core.api.Assertions.entry("child", 3L),
                org.assertj.core.api.Assertions.entry("parent", 3L));
        assertThat(again.values()).containsOnly(0L);
        assertThat(count(source, "\"parent\" WHERE \"company_id\" = 8")).isEqualTo(2);
    }

    @Test
    void shouldFindTablesByColumnsAndOrderParentsFirst() throws SQLException {
        try (Connection connection = source.getConnection()) {
            // Act
            List<String> tables = TenantTables.withColumns(connection, "COMPANY_ID");
            List<String> ordered = TenantTables.order(tables, TenantTables.foreignParents(connection, tables));

            // Assert
            assertThat(tables).containsExactlyInAnyOrder("child", "log", "parent", "session");
            assertThat(ordered.indexOf("parent")).isLessThan(ordered.indexOf("child"));
        }
    }

    @Test
    void shouldRefuseCircularForeignKeys() {
        assertThatThrownBy(() -> TenantTables.order(Arrays.asList("a", "b"),
                java.util.Map.of("a", java.util.Set.of("b"), "b", java.util.Set.of("a"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("melingkar");
    }

    private static void fill(DataSource db, long company, int count) throws SQLException {
        long base = company * 100_000;
        try (Connection connection = db.getConnection(); Statement statement = connection.createStatement()) {
            for (int i = 0; i < count; i++) {
                statement.addBatch("INSERT INTO \"parent\" VALUES (" + (base + i) + ", " + company + ", 'p" + i + "')");
                statement.addBatch("INSERT INTO \"child\" VALUES (" + (company == 7 ? i : base + i) + ", " + company + ", " + (base + i) + ")");
            }
            statement.executeBatch();
        }
    }

    private static long count(DataSource db, String from) throws SQLException {
        try (Connection connection = db.getConnection(); Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM " + from)) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private static void execute(DataSource db, String... sql) throws SQLException {
        try (Connection connection = db.getConnection(); Statement statement = connection.createStatement()) {
            for (String each : sql) statement.execute(each);
        }
    }

    private static DataSource database() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return db;
    }

    private static RoutedTenant tenant(String key) {
        RegistryTenant tenant = new RegistryTenant();
        tenant.setTenantKey(key);
        tenant.setStatus("ACTIVE");
        return new RoutedTenant(tenant, null);
    }
}
