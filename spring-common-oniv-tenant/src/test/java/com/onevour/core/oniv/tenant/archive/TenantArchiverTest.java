package com.onevour.core.oniv.tenant.archive;

import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.dialect.DatabaseDialect;
import com.onevour.core.oniv.tenant.dialect.MariaDbDialect;
import com.onevour.core.oniv.tenant.move.MovePurpose;
import com.onevour.core.oniv.tenant.move.TenantDataMover;
import com.onevour.core.oniv.tenant.move.TenantTable;
import com.onevour.core.oniv.tenant.provisioning.TenantFile;
import com.onevour.core.oniv.tenant.provisioning.TenantFileStore;
import com.onevour.core.registry.model.RegistryTenant;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** arsip tenant: ditulis per chunk, terenkripsi, diverifikasi, dan bisa dipulihkan ke database kosong */
class TenantArchiverTest {

    /** H2: kutip ganda, tanpa perintah sesi MariaDB */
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
    };

    /** kunci palsu: dibungkus = base64 apa adanya (Vault di produksi) */
    static final ArchiveKeys KEYS = new ArchiveKeys() {
        @Override
        public DataKey generate() {
            byte[] key = new byte[32];
            new java.security.SecureRandom().nextBytes(key);
            return new DataKey(key, "test:" + Base64.getEncoder().encodeToString(key));
        }

        @Override
        public byte[] unwrap(String wrapped) {
            return Base64.getDecoder().decode(wrapped.substring(5));
        }
    };

    @TempDir
    Path folder;

    private final DataSource source = database();
    private final DataSource main = database();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-21T10:00:00Z"), ZoneOffset.UTC);

    private final List<TenantTable> tables = Arrays.asList(
            TenantTable.rows("parent", "\"company_id\" = ?", 7L),
            TenantTable.rows("child", "\"company_id\" = ?", 7L),
            TenantTable.rows("note", "\"company_id\" = ?", 7L));

    private final TenantDataMover mover = new TenantDataMover() {
        @Override
        public List<TenantTable> tables(Connection connection, RoutedTenant tenant, MovePurpose purpose) {
            return tables;
        }
    };

    @Test
    void shouldArchiveEveryTenantRowEncryptedAndRestoreIntoEmptyDatabase() throws Exception {
        // Arrange: 25.001 baris parent (lewat 2 chunk keyset 10.000), anak, tabel tanpa primary key, tenant lain
        schema(source);
        fill(source, 7L, 25_001);
        fill(source, 8L, 3);
        TenantArchiver archiver = archiver();
        int[] heartbeats = {0};

        // Act
        ArchiveStore.Archive archive = archiver.archive(source, tenant("7"), () -> heartbeats[0]++);
        DataSource restored = database();
        schema(restored);
        Map<String, Long> rows = archiver.restore(archive.getArchiveId(), restored, tenant("7"), null);

        // Assert
        assertThat(archive.getStatus()).isEqualTo(ArchiveStore.READY);
        assertThat(archive.getRowsTotal()).isEqualTo(25_001L * 3);
        assertThat(archive.getExpiresAt()).isEqualTo(clock.millis() + Duration.ofDays(30).toMillis());
        assertThat(heartbeats[0]).isGreaterThanOrEqualTo(3);
        assertThat(rows).containsEntry("parent", 25_001L).containsEntry("child", 25_001L).containsEntry("note", 25_001L);
        assertThat(dump(restored, "parent")).isEqualTo(dump(source, "parent", 7L));
        assertThat(dump(restored, "note")).isEqualTo(dump(source, "note", 7L));
        assertThat(count(restored, "\"parent\" WHERE \"company_id\" = 8")).isZero();
        // ** isi arsip tidak terbaca tanpa kunci: tidak ada nama baris tenant dalam bentuk teks
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path file : (Iterable<Path>) files.filter(p -> p.toString().endsWith(".enc"))::iterator) {
                assertThat(new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1)).doesNotContain("nama-");
            }
        }
    }

    @Test
    void shouldRefuseRestoreIntoTenantThatAlreadyHasRows() throws Exception {
        // Arrange
        schema(source);
        fill(source, 7L, 5);
        TenantArchiver archiver = archiver();
        ArchiveStore.Archive archive = archiver.archive(source, tenant("7"), () -> {
        });

        // Act: pulihkan ke database asal yang masih berisi tenant 7
        Throwable refused = catchThrowable(() -> archiver.restore(archive.getArchiveId(), source, tenant("7"), null));

        // Assert
        assertThat(((TenantDatabaseException) refused).getStatus()).isEqualTo(409);
    }

    @Test
    void shouldFailRestoreWhenArchiveFileWasChanged() throws Exception {
        // Arrange: satu byte file baris parent diubah setelah arsip ditulis
        schema(source);
        fill(source, 7L, 50);
        TenantArchiver archiver = archiver();
        ArchiveStore.Archive archive = archiver.archive(source, tenant("7"), () -> {
        });
        Path parent;
        try (Stream<Path> files = Files.walk(folder)) {
            parent = files.filter(p -> p.getFileName().toString().endsWith("-parent.jsonl.gz.enc")).findFirst().orElseThrow();
        }
        byte[] bytes = Files.readAllBytes(parent);
        bytes[bytes.length - 20] ^= 1;
        Files.write(parent, bytes);
        DataSource restored = database();
        schema(restored);

        // Act
        Throwable failed = catchThrowable(() -> archiver.restore(archive.getArchiveId(), restored, tenant("7"), null));

        // Assert: tidak ada baris rusak yang masuk
        assertThat(failed).isNotNull();
        assertThat(count(restored, "\"parent\"")).isZero();
    }

    @Test
    void shouldArchiveFilesEncryptedAndRestoreThem() throws Exception {
        // Arrange
        schema(source);
        TenantArchiver archiver = archiver();
        ArchiveStore.Archive archive = archiver.archive(source, tenant("7"), () -> {
        });
        TenantFile file = new TenantFile("s3", "photo/7/a.jpg");
        try (OutputStream out = archiver.fileOutput(archive.getArchiveId(), file)) {
            out.write("isi-foto".getBytes(StandardCharsets.UTF_8));
        }
        Map<TenantFile, String> written = new HashMap<>();
        TenantFileStore store = new TenantFileStore() {
            @Override
            public void delete(TenantFile f) {
            }

            @Override
            public void restore(TenantFile f, InputStream content) throws Exception {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                content.transferTo(out);
                written.put(f, out.toString(StandardCharsets.UTF_8));
            }
        };
        DataSource restored = database();
        schema(restored);

        // Act
        archiver.restore(archive.getArchiveId(), restored, tenant("7"), store);

        // Assert
        assertThat(written).containsEntry(file, "isi-foto");
    }

    @Test
    void shouldDeleteArchiveContentWhenExpired() throws Exception {
        // Arrange
        schema(source);
        fill(source, 7L, 2);
        TenantArchiver archiver = archiver();
        ArchiveStore.Archive archive = archiver.archive(source, tenant("7"), () -> {
        });
        Clock later = Clock.offset(clock, Duration.ofDays(31));

        // Act
        new ArchiveExpiry(archiver.getStore(), archiver.getStorage(), later).run();

        // Assert
        assertThat(archiver.getStore().find(archive.getArchiveId()).orElseThrow().getStatus()).isEqualTo(ArchiveStore.EXPIRED);
        try (Stream<Path> files = Files.walk(folder)) {
            assertThat(files.filter(Files::isRegularFile)).isEmpty();
        }
    }

    private TenantArchiver archiver() {
        return new TenantArchiver(H2, mover, new LocalArchiveStorage(folder), KEYS, new ArchiveStore(main), "ERP",
                Duration.ofDays(30), clock);
    }

    private static void schema(DataSource db) throws SQLException {
        execute(db, "CREATE TABLE \"parent\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" BIGINT, \"name\" VARCHAR(50), "
                        + "\"amount\" DECIMAL(18, 4), \"active\" BOOLEAN, \"created\" TIMESTAMP, \"photo\" VARBINARY(16))",
                "CREATE TABLE \"child\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" BIGINT, \"parent_id\" BIGINT REFERENCES \"parent\"(\"id\"))",
                "CREATE TABLE \"note\" (\"company_id\" BIGINT, \"text\" VARCHAR(50))");
    }

    private static void fill(DataSource db, long company, int count) throws SQLException {
        try (Connection c = db.getConnection(); Statement s = c.createStatement()) {
            long base = company * 1_000_000;
            s.execute("INSERT INTO \"parent\" SELECT " + base + " + X, " + company + ", 'nama-' || X, X / 3.0, MOD(X, 2) = 0, "
                    + "TIMESTAMP '2026-01-01 08:00:00' + X * INTERVAL '1' MINUTE, CASE WHEN MOD(X, 5) = 0 THEN NULL ELSE X'0A0B' END "
                    + "FROM SYSTEM_RANGE(1, " + count + ")");
            s.execute("INSERT INTO \"child\" SELECT " + base + " + X, " + company + ", " + base + " + X FROM SYSTEM_RANGE(1, " + count + ")");
            s.execute("INSERT INTO \"note\" SELECT " + company + ", 'catatan ' || X FROM SYSTEM_RANGE(1, " + count + ")");
        }
    }

    private static List<String> dump(DataSource db, String table) throws SQLException {
        return dump(db, table, null);
    }

    private static List<String> dump(DataSource db, String table, Long company) throws SQLException {
        List<String> rows = new ArrayList<>();
        String filter = company == null ? "" : " WHERE \"company_id\" = " + company;
        try (Connection c = db.getConnection(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT * FROM \"" + table + "\"" + filter)) {
            int columns = r.getMetaData().getColumnCount();
            while (r.next()) {
                StringBuilder row = new StringBuilder();
                for (int i = 1; i <= columns; i++) {
                    Object value = r.getObject(i);
                    row.append(value instanceof byte[] ? Arrays.toString((byte[]) value) : String.valueOf(value)).append('|');
                }
                rows.add(row.toString());
            }
        }
        rows.sort(String::compareTo);
        return rows;
    }

    private static long count(DataSource db, String from) throws SQLException {
        try (Connection c = db.getConnection(); Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT COUNT(*) FROM " + from)) {
            r.next();
            return r.getLong(1);
        }
    }

    private static void execute(DataSource db, String... sql) throws SQLException {
        try (Connection c = db.getConnection(); Statement s = c.createStatement()) {
            for (String each : sql) s.execute(each);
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
        tenant.setOnivTenantId("01M9SWEEK98DV3SVT9CEW8FTHT");
        tenant.setStatus("SUSPENDED");
        return new RoutedTenant(tenant, null);
    }
}
