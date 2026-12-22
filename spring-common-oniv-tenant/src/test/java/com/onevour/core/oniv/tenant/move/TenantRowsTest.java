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

        // ** H2 tidak punya ON DUPLICATE KEY UPDATE tanpa mode MySQL: MERGE .. KEY setara upsert primary key
        @Override
        public String upsert(String quotedTable, List<String> quotedColumns, List<String> quotedKey) {
            return "MERGE INTO " + quotedTable + " (" + String.join(", ", quotedColumns) + ") KEY (" + String.join(", ", quotedKey)
                    + ") VALUES (" + String.join(", ", java.util.Collections.nCopies(quotedColumns.size(), "?")) + ")";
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
                    "CREATE TABLE \"session\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" BIGINT)",
                    // ** pindah online: primary key gabungan dan tabel tanpa primary key (kolom tenant bernama lain)
                    "CREATE TABLE \"line\" (\"doc\" BIGINT, \"no\" INT, \"tenant\" BIGINT, \"qty\" INT, PRIMARY KEY (\"doc\", \"no\"))",
                    "CREATE TABLE \"note\" (\"tenant\" BIGINT, \"text\" VARCHAR(20))");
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

    // ---------------------------------------------------------------- pindah DB online

    /** progres di memori; {@code failAfter} = simpan ke-n melempar (aplikasi mati di tengah salin) */
    static final class MemoryProgress implements CopyProgress {
        final java.util.Map<String, MoveTableProgress> tables = new java.util.LinkedHashMap<>();
        int saves;
        int failAfter = Integer.MAX_VALUE;

        @Override
        public List<MoveTableProgress> tables() {
            List<MoveTableProgress> copy = new ArrayList<>();
            for (MoveTableProgress each : tables.values()) {
                MoveTableProgress clone = MoveTableProgress.of(each.getTableName(), each.getOrdinal(), each.getMode());
                clone.setLastPk(each.getLastPk());
                clone.setRowsCopied(each.getRowsCopied());
                clone.setDone(each.isDone());
                copy.add(clone);
            }
            copy.sort(java.util.Comparator.comparingInt(MoveTableProgress::getOrdinal));
            return copy;
        }

        @Override
        public void save(MoveTableProgress progress) {
            if (++saves > failAfter) throw new IllegalStateException("aplikasi mati");
            // ** salinan, seperti baris di database: perubahan objek setelah simpan tidak ikut tersimpan
            MoveTableProgress copy = MoveTableProgress.of(progress.getTableName(), progress.getOrdinal(), progress.getMode());
            copy.setLastPk(progress.getLastPk());
            copy.setRowsCopied(progress.getRowsCopied());
            copy.setDone(progress.isDone());
            tables.put(progress.getTableName(), copy);
        }
    }

    private void onlineTables() {
        copyTables.add(TenantTable.rows("line", "\"tenant\" = ?", 7L));
        copyTables.add(TenantTable.rows("note", "\"tenant\" = ?", 7L));
        removeTables.add(TenantTable.rows("line", "\"tenant\" = ?", 7L));
        removeTables.add(TenantTable.rows("note", "\"tenant\" = ?", 7L));
    }

    private static void lines(DataSource db, long tenant, int docs, int perDoc) throws SQLException {
        try (Connection connection = db.getConnection(); Statement statement = connection.createStatement()) {
            for (int d = 0; d < docs; d++) {
                for (int n = 0; n < perDoc; n++) {
                    statement.addBatch("INSERT INTO \"line\" VALUES (" + (tenant * 1000 + d) + ", " + n + ", " + tenant + ", " + n + ")");
                }
            }
            statement.executeBatch();
        }
    }

    @Test
    void shouldCountTenantRowsOfTablesCopiedWholeAtCutoverWithoutWriting() throws SQLException {
        // Arrange: note tanpa primary key, log memakai id baru, line tidak tertangkap
        onlineTables();
        fill(source, 7L, 5);
        lines(source, 7L, 3, 2);
        execute(source, "INSERT INTO \"note\" VALUES (7, 'a')", "INSERT INTO \"note\" VALUES (7, 'b')", "INSERT INTO \"note\" VALUES (8, 'c')");
        TenantRows online = new TenantRows(H2, mover);

        // Act
        List<TenantRows.FullCopy> found = online.fullCopies(source, tenant, table -> !table.getName().equals("line"), null);
        List<TenantRows.FullCopy> planned = online.fullCopies(source, tenant, table -> true, java.util.Collections.singleton("parent"));

        // Assert
        assertThat(found).extracting(TenantRows.FullCopy::getTable, TenantRows.FullCopy::getReason, TenantRows.FullCopy::getRows)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple("log", TenantRows.FullCopy.NEW_IDS, count(source, "\"log\" WHERE \"company_id\" = 7")),
                        org.assertj.core.groups.Tuple.tuple("line", TenantRows.FullCopy.NOT_CAPTURED, 6L),
                        org.assertj.core.groups.Tuple.tuple("note", TenantRows.FullCopy.NO_PRIMARY_KEY, 2L));
        assertThat(planned).extracting(TenantRows.FullCopy::getTable, TenantRows.FullCopy::getReason)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("parent", TenantRows.FullCopy.PLANNED));
        assertThat(count(target, "\"parent\"")).isZero();
    }

    @Test
    void shouldResumeKeysetCopyFromLastPkAfterInterruption() throws SQLException {
        // Arrange: chunk 100 baris, parent / child 350 baris, line PK gabungan 7 x 50
        onlineTables();
        fill(source, 7L, 350);
        fill(source, 8L, 5);
        lines(source, 7L, 7, 50);
        lines(source, 8L, 2, 3);
        TenantRows online = new TenantRows(H2, mover, 100);
        MemoryProgress progress = new MemoryProgress();
        progress.failAfter = 8; // 6 tabel rencana + 2 chunk parent

        // Act: chunk parent ketiga sudah commit di tujuan tetapi last_pk-nya tidak tersimpan (mati di antara keduanya)
        assertThatThrownBy(() -> online.copyOnline(source, target, tenant, progress)).hasMessageContaining("aplikasi mati");
        long parentsBefore = count(target, "\"parent\"");
        progress.failAfter = Integer.MAX_VALUE;
        long resumed = online.copyOnline(source, target, tenant, progress);

        // Assert: lanjut dari last_pk tersimpan (chunk ketiga ditulis ulang lewat upsert), hasil sama dengan asal
        assertThat(parentsBefore).isEqualTo(300);
        assertThat(resumed).isEqualTo(150 + 350 + 350);
        assertThat(count(target, "\"parent\" WHERE \"company_id\" = 7")).isEqualTo(350);
        assertThat(count(target, "\"child\" WHERE \"company_id\" = 7")).isEqualTo(350);
        assertThat(count(target, "\"line\" WHERE \"tenant\" = 7")).isEqualTo(350);
        assertThat(count(target, "\"parent\" WHERE \"company_id\" = 8")).isZero();
        assertThat(progress.tables.get("parent").getRowsCopied()).isEqualTo(350);
        assertThat(progress.tables.get("line").isDone()).isTrue();
        // tabel tanpa primary key dan tabel id baru menunggu cutover; removeOnly tidak masuk rencana
        assertThat(progress.tables.get("note").getMode()).isEqualTo(MoveTableProgress.Mode.FULL);
        assertThat(progress.tables.get("log").getMode()).isEqualTo(MoveTableProgress.Mode.FULL);
        assertThat(progress.tables).doesNotContainKey("session");
        assertThat(count(target, "\"note\"")).isZero();
    }

    @Test
    void shouldUpsertWhenRowsAreCopiedAgain() throws SQLException {
        // Arrange
        fill(source, 7L, 30);
        TenantRows online = new TenantRows(H2, mover, 10);
        MemoryProgress progress = new MemoryProgress();
        online.copyOnline(source, target, tenant, progress);
        execute(source, "UPDATE \"parent\" SET \"name\" = 'baru' WHERE \"id\" = 700005");
        MoveTableProgress parent = progress.tables.get("parent");
        parent.setLastPk(null);
        parent.setDone(false);
        parent.setRowsCopied(0);

        // Act: tabel parent disalin ulang dari awal ke tujuan yang sudah berisi
        online.copyOnline(source, target, tenant, progress);

        // Assert: tidak gagal, tidak ganda, nilai terbaru
        assertThat(count(target, "\"parent\" WHERE \"company_id\" = 7")).isEqualTo(30);
        assertThat(count(target, "\"parent\" WHERE \"name\" = 'baru'")).isEqualTo(1);
    }

    @Test
    void shouldRecopyChangedRowsAndRemoveRowsGoneFromSource() throws SQLException {
        // Arrange
        onlineTables();
        fill(source, 7L, 20);
        lines(source, 7L, 2, 3);
        TenantRows online = new TenantRows(H2, mover, 7);
        online.copyOnline(source, target, tenant, new MemoryProgress());
        // perubahan setelah salin: ubah, hapus (anak dan induk), sisip, pindah tenant
        execute(source, "UPDATE \"parent\" SET \"name\" = 'ubah' WHERE \"id\" = 700001",
                "DELETE FROM \"child\" WHERE \"id\" = 2", "DELETE FROM \"parent\" WHERE \"id\" = 700002",
                "INSERT INTO \"parent\" VALUES (700100, 7, 'sisip')", "UPDATE \"parent\" SET \"company_id\" = 8 WHERE \"id\" = 700003",
                "DELETE FROM \"child\" WHERE \"id\" = 3",
                "DELETE FROM \"line\" WHERE \"doc\" = 7000 AND \"no\" = 1", "UPDATE \"line\" SET \"qty\" = 99 WHERE \"doc\" = 7001 AND \"no\" = 2");
        java.util.Map<String, List<List<Object>>> changes = new java.util.LinkedHashMap<>();
        // urut sengaja anak sesudah induk di map: library tetap menghapus anak dulu
        changes.put("parent", Arrays.asList(Arrays.asList(700001L), Arrays.asList("700002"), Arrays.asList(700100L), Arrays.asList(700003L),
                Arrays.asList(700001L)));
        changes.put("child", Arrays.asList(Arrays.asList(2L), Arrays.asList(3L)));
        changes.put("line", Arrays.asList(Arrays.asList(7000L, 1), Arrays.asList("7001", "2")));

        // Act
        long touched = online.recopy(source, target, tenant, changes);

        // Assert
        assertThat(touched).isEqualTo(8);
        assertThat(count(target, "\"parent\" WHERE \"name\" = 'ubah'")).isEqualTo(1);
        assertThat(count(target, "\"parent\" WHERE \"id\" IN (700002, 700003)")).isZero();
        assertThat(count(target, "\"parent\" WHERE \"id\" = 700100")).isEqualTo(1);
        assertThat(count(target, "\"child\" WHERE \"id\" IN (2, 3)")).isZero();
        assertThat(count(target, "\"line\" WHERE \"doc\" = 7000")).isEqualTo(2);
        assertThat(count(target, "\"line\" WHERE \"qty\" = 99")).isEqualTo(1);
        assertThat(count(target, "\"parent\" WHERE \"company_id\" = 7")).isEqualTo(count(source, "\"parent\" WHERE \"company_id\" = 7"));
    }

    @Test
    void shouldCopyTablesWithoutKeyAtCutoverAndVerifyCounts() throws SQLException {
        // Arrange
        onlineTables();
        fill(source, 7L, 15);
        execute(source, "INSERT INTO \"note\" VALUES (7, 'a'), (7, 'b'), (8, 'lain')",
                "INSERT INTO \"log\" (\"id\", \"company_id\", \"note\") VALUES (1, 7, 'a')", "INSERT INTO \"region\" VALUES ('JKT')");
        TenantRows online = new TenantRows(H2, mover, 4);
        MemoryProgress progress = new MemoryProgress();
        online.copyOnline(source, target, tenant, progress);
        // sisa cutover yang terputus sebelumnya
        execute(target, "INSERT INTO \"note\" VALUES (7, 'sisa')");

        // Act: cutover dua kali (diulang setelah restart)
        long full = online.cutover(source, target, tenant, progress);
        progress.tables.get("note").setDone(false);
        online.cutover(source, target, tenant, progress);

        // Assert: sisa salinan lama dibuang, baris FULL tidak ganda
        assertThat(full).isEqualTo(2 + 1);
        assertThat(count(target, "\"note\" WHERE \"tenant\" = 7")).isEqualTo(2);
        assertThat(count(target, "\"log\" WHERE \"company_id\" = 7")).isEqualTo(1);
        assertThat(count(target, "\"region\"")).isEqualTo(1);
    }

    @Test
    void shouldFailCutoverWhenRowCountsDifferAndWhenFullTableIsTooBig() throws SQLException {
        // Arrange
        onlineTables();
        fill(source, 7L, 5);
        execute(source, "INSERT INTO \"note\" VALUES (7, 'a'), (7, 'b')");
        TenantRows online = new TenantRows(H2, mover, 4);
        MemoryProgress progress = new MemoryProgress();
        online.copyOnline(source, target, tenant, progress);
        TenantRows.CutoverGuard small = new TenantRows.CutoverGuard() {
            @Override
            public boolean allowFull(String table, long rows) {
                return rows < 2;
            }
        };

        // Act + Assert
        assertThatThrownBy(() -> online.cutover(source, target, tenant, progress, small)).hasMessageContaining("terlalu besar");
        execute(source, "INSERT INTO \"parent\" VALUES (700099, 7, 'tanpa capture')");
        assertThatThrownBy(() -> online.cutover(source, target, tenant, progress)).hasMessageContaining("jumlah baris tabel parent");
    }

    @Test
    void shouldPlanNewTableAddedMidMoveAndRefuseTargetWithTenantRows() throws SQLException {
        // Arrange
        fill(source, 7L, 3);
        TenantRows online = new TenantRows(H2, mover, 10);
        MemoryProgress progress = new MemoryProgress();
        online.copyOnline(source, target, tenant, progress);
        lines(source, 7L, 1, 4);
        copyTables.add(TenantTable.rows("line", "\"tenant\" = ?", 7L));

        // Act
        List<TenantTable> fresh = online.unplanned(source, tenant, progress);
        online.copyOnline(source, target, tenant, progress, table -> !table.getName().equals("note"));

        // Assert
        assertThat(fresh).extracting(TenantTable::getName).containsExactly("line");
        assertThat(progress.tables.get("line").getOrdinal()).isEqualTo(progress.tables.size() - 1);
        assertThat(count(target, "\"line\"")).isEqualTo(4);
        MemoryProgress other = new MemoryProgress();
        assertThatThrownBy(() -> online.copyOnline(source, target, tenant, other)).hasMessageContaining("sudah berisi");
    }

    @Test
    void shouldSkipChildWhoseParentArrivedAfterParentPassAndCatchUpLater() throws SQLException {
        // Arrange: tabel parent selesai, lalu aplikasi menulis induk + anak baru sebelum tabel child disalin
        fill(source, 7L, 5);
        TenantRows online = new TenantRows(H2, mover, 100);
        MemoryProgress progress = new MemoryProgress();
        progress.failAfter = 5 + 1; // 5 tabel rencana + chunk parent
        assertThatThrownBy(() -> online.copyOnline(source, target, tenant, progress)).hasMessageContaining("aplikasi mati");
        execute(source, "INSERT INTO \"parent\" VALUES (799999, 7, 'baru')", "INSERT INTO \"child\" VALUES (9999, 7, 799999)");
        progress.failAfter = Integer.MAX_VALUE;

        // Act: child dengan induk yang belum ada di tujuan dilewati, bukan menggagalkan salin
        online.copyOnline(source, target, tenant, progress);
        long before = count(target, "\"child\" WHERE \"company_id\" = 7");
        java.util.Map<String, List<List<Object>>> changes = new java.util.LinkedHashMap<>();
        changes.put("parent", java.util.Collections.singletonList(Arrays.asList(799999L)));
        changes.put("child", java.util.Collections.singletonList(Arrays.asList(9999L)));
        online.recopy(source, target, tenant, changes);

        // Assert
        assertThat(before).isEqualTo(5);
        assertThat(count(target, "\"child\" WHERE \"company_id\" = 7")).isEqualTo(6);
        assertThat(count(target, "\"parent\" WHERE \"id\" = 799999")).isEqualTo(1);
    }

    @Test
    void shouldWriteRowValueKeysetOnPostgresAndExpandedKeysetOnMariaDb() {
        List<String> key = Arrays.asList("\"a\"", "\"b\"");
        assertThat(new com.onevour.core.oniv.tenant.dialect.PostgresDialect().keysetAfter(key)).isEqualTo("(\"a\", \"b\") > (?, ?)");
        assertThat(new MariaDbDialect().keysetAfter(key)).isEqualTo("((\"a\" > ?) OR (\"a\" = ? AND \"b\" > ?))");
        assertThat(new MariaDbDialect().keysetParams(Arrays.asList(1, 2))).containsExactly(1, 1, 2);
        assertThat(new com.onevour.core.oniv.tenant.dialect.PostgresDialect().upsert("\"t\"", Arrays.asList("\"a\"", "\"v\""),
                Arrays.asList("\"a\""))).isEqualTo("INSERT INTO \"t\" (\"a\", \"v\") VALUES (?, ?) ON CONFLICT (\"a\") DO UPDATE SET \"v\" = EXCLUDED.\"v\"");
        assertThat(new MariaDbDialect().upsert("`t`", Arrays.asList("`a`"), Arrays.asList("`a`")))
                .isEqualTo("INSERT INTO `t` (`a`) VALUES (?) ON DUPLICATE KEY UPDATE `a` = `a`");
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
