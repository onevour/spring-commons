package com.onevour.core.oniv.tenant.export;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onevour.core.oniv.tenant.RoutedTenant;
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
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ekspor pelanggan: ZIP CSV per tabel, hanya baris tenant itu, tanpa tabel / kolom rahasia, dengan lampiran */
class TenantExporterTest {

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

    @TempDir
    Path folder;

    private final DataSource source = database();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-23T10:00:00Z"), ZoneOffset.UTC);

    private final TenantDataMover mover = new TenantDataMover() {
        @Override
        public List<TenantTable> tables(Connection connection, RoutedTenant tenant, MovePurpose purpose) {
            Long company = Long.valueOf(tenant.getTenantKey());
            // ** child muncul dua kali (urutan hapus purge): diekspor sekali
            return Arrays.asList(TenantTable.rows("child", "\"company_id\" = ?", company),
                    TenantTable.rows("parent", "\"company_id\" = ?", company),
                    TenantTable.rows("child", "\"company_id\" = ?", company),
                    TenantTable.rows("sec_user", "\"company_id\" = ?", company),
                    TenantTable.rows("sec_session", "\"company_id\" = ?", company),
                    TenantTable.rows("note", "\"company_id\" = ?", company));
        }
    };

    private final ExportExclusions excluded = ExportExclusions.none().table("SEC_SESSION").columns("sec_user", "password_hash", "MFA_SECRET");

    @Test
    void shouldExportOnlyTenantRowsAsCsvWithoutSecretTablesOrColumns() throws Exception {
        // Arrange: tenant 7 (25.001 baris parent, lewat 2 chunk) dan tenant 8 di database yang sama
        schema(source);
        fill(source, 7L, 25_001);
        fill(source, 8L, 3);
        int[] heartbeats = {0};

        // Act
        TenantExporter.Result result = exporter().export(source, tenant("7"), "exp-0001-abcd", excluded, null, null, () -> heartbeats[0]++);

        // Assert
        Map<String, String> zip = unzip(Files.readAllBytes(folder.resolve("exports/ERP/7/exp-0001-abcd.zip")));
        assertThat(result.getKey()).isEqualTo("exports/ERP/7/exp-0001-abcd.zip");
        assertThat(result.getTables()).isEqualTo(4);
        assertThat(result.getRows()).isEqualTo(25_001L * 3 + 1);
        assertThat(result.getBytes()).isEqualTo(Files.size(folder.resolve(result.getKey())));
        assertThat(heartbeats[0]).isGreaterThanOrEqualTo(3);
        assertThat(zip.keySet()).containsExactly("tables/001-child.csv", "tables/002-parent.csv", "tables/003-sec_user.csv",
                "tables/004-note.csv", "manifest.json");
        String parent = zip.get("tables/002-parent.csv");
        assertThat(parent).startsWith("\uFEFFid,company_id,name,amount,active,photo\r\n");
        assertThat(parent.split("\r\n")).hasSize(25_002);
        assertThat(parent).contains("7000001,7,nama-1,").doesNotContain(",8,nama-");
        assertThat(zip.get("tables/001-child.csv")).doesNotContain("8000001");
        // ** kolom rahasia tidak ada (header dan nilai)
        assertThat(zip.get("tables/003-sec_user.csv")).isEqualTo("\uFEFFid,company_id,username\r\n1,7,budi\r\n")
                .doesNotContain("rahasia");
        // ** koma, kutip, dan baris baru dikutip RFC 4180
        assertThat(zip.get("tables/004-note.csv")).contains("\"catatan 1, \"\"penting\"\"\nbaris dua\"");
        JsonNode manifest = new ObjectMapper().readTree(zip.get("manifest.json"));
        assertThat(manifest.get("tenant_key").asText()).isEqualTo("7");
        assertThat(manifest.get("tables").get(1).get("rows").asLong()).isEqualTo(25_001L);
        assertThat(manifest.get("excluded").get("tables").toString()).contains("sec_session");
        // ** H2 menolak START TRANSACTION WITH CONSISTENT SNAPSHOT (dialek MariaDB): jalur cadangan per chunk; snapshot asli di ExportSnapshotIT
        assertThat(manifest.get("consistency").asText()).isEqualTo("CHUNK");
    }

    @Test
    void shouldAddTenantFilesAndListMissingOnes() throws Exception {
        // Arrange
        schema(source);
        fill(source, 7L, 2);
        Map<String, byte[]> stored = new LinkedHashMap<>();
        stored.put("photos/7/a.jpg", new byte[]{1, 2, 3});
        TenantFileStore files = new TenantFileStore() {
            @Override
            public void delete(TenantFile file) {
            }

            @Override
            public InputStream open(TenantFile file) {
                byte[] bytes = stored.get(file.getKey());
                return bytes == null ? null : new ByteArrayInputStream(bytes);
            }
        };

        // Act: key "../" tidak boleh keluar dari folder files/
        TenantExporter.Result result = exporter().export(source, tenant("7"), "exp-0002-abcd", excluded, sink -> {
            sink.accept(new TenantFile("hr", "photos/7/a.jpg"));
            sink.accept(new TenantFile("hr", "photos/7/hilang.jpg"));
        }, files, () -> {
        });

        // Assert
        Map<String, String> zip = unzip(Files.readAllBytes(folder.resolve(result.getKey())));
        assertThat(result.getFiles()).isEqualTo(1);
        assertThat(zip).containsKey("files/hr/photos/7/a.jpg");
        assertThat(new ObjectMapper().readTree(zip.get("manifest.json")).get("files").get("missing").toString())
                .contains("hr/photos/7/hilang.jpg");
    }

    @Test
    void shouldRemovePartialZipWhenExportFails() throws Exception {
        // Arrange: tabel sec_user tidak ada = query gagal di tengah
        execute(source, "CREATE TABLE \"child\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" BIGINT)",
                "CREATE TABLE \"parent\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" BIGINT)");

        // Act + Assert
        assertThatThrownBy(() -> exporter().export(source, tenant("7"), "exp-0003-abcd", excluded, null, null, () -> {
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining("ekspor tenant 7 gagal");
        assertThat(folder.resolve("exports/ERP/7/exp-0003-abcd.zip")).doesNotExist();
    }

    @Test
    void shouldQuoteOnlyValuesThatNeedIt() throws Exception {
        java.io.StringWriter out = new java.io.StringWriter();
        TenantExporter.writeLine(out, Arrays.asList("a", "b,c", "d\"e", "", "f\rg"));
        assertThat(out.toString()).isEqualTo("a,\"b,c\",\"d\"\"e\",,\"f\rg\"\r\n");
    }

    @Test
    void shouldKeepHeartbeatGoingWhileReadingLargeTableWithoutPrimaryKey() throws Exception {
        // Arrange: hanya tabel note (tanpa primary key, dibaca satu cursor) dengan 25.000 baris
        schema(source);
        fill(source, 7L, 25_000);
        TenantDataMover noteOnly = new TenantDataMover() {
            @Override
            public List<TenantTable> tables(Connection connection, RoutedTenant tenant, MovePurpose purpose) {
                return Arrays.asList(TenantTable.rows("note", "\"company_id\" = ?", 7L));
            }
        };
        int[] heartbeats = {0};

        // Act
        TenantExporter.Result result = new TenantExporter(H2, noteOnly, new LocalExportStorage(folder), "ERP", clock)
                .export(source, tenant("7"), "exp-0001-nopk", excluded, null, null, () -> heartbeats[0]++);

        // Assert: tiap 10.000 baris (pelari lain tidak menganggap ekspor ini mati di tengah tabel besar)
        assertThat(result.getRows()).isEqualTo(25_000L);
        assertThat(heartbeats[0]).isGreaterThanOrEqualTo(2);
    }

    private TenantExporter exporter() {
        return new TenantExporter(H2, mover, new LocalExportStorage(folder), "ERP", clock);
    }

    static Map<String, String> unzip(byte[] bytes) throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8)) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int read;
                while ((read = zip.read(buffer)) >= 0) out.write(buffer, 0, read);
                entries.put(entry.getName(), new String(out.toByteArray(), StandardCharsets.UTF_8));
            }
        }
        return entries;
    }

    static void schema(DataSource db) throws SQLException {
        execute(db, "CREATE TABLE \"parent\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" BIGINT, \"name\" VARCHAR(50), "
                        + "\"amount\" DECIMAL(18, 4), \"active\" BOOLEAN, \"photo\" VARBINARY(16))",
                "CREATE TABLE \"child\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" BIGINT, \"parent_id\" BIGINT REFERENCES \"parent\"(\"id\"))",
                "CREATE TABLE \"note\" (\"company_id\" BIGINT, \"text\" VARCHAR(80))",
                "CREATE TABLE \"sec_user\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" BIGINT, \"username\" VARCHAR(50), "
                        + "\"password_hash\" VARCHAR(100), \"mfa_secret\" VARCHAR(100))",
                "CREATE TABLE \"sec_session\" (\"id\" BIGINT PRIMARY KEY, \"company_id\" BIGINT, \"token\" VARCHAR(100))");
    }

    static void fill(DataSource db, long company, int count) throws SQLException {
        try (Connection c = db.getConnection(); Statement s = c.createStatement()) {
            long base = company * 1_000_000;
            s.execute("INSERT INTO \"parent\" SELECT " + base + " + X, " + company + ", 'nama-' || X, X / 3.0, MOD(X, 2) = 0, "
                    + "CASE WHEN MOD(X, 5) = 0 THEN NULL ELSE X'0A0B' END FROM SYSTEM_RANGE(1, " + count + ")");
            s.execute("INSERT INTO \"child\" SELECT " + base + " + X, " + company + ", " + base + " + X FROM SYSTEM_RANGE(1, " + count + ")");
            s.execute("INSERT INTO \"note\" VALUES (" + company + ", 'catatan 1, \"penting\"' || CHAR(10) || 'baris dua')");
            s.execute("INSERT INTO \"note\" SELECT " + company + ", 'catatan ' || X FROM SYSTEM_RANGE(2, " + count + ")");
            s.execute("INSERT INTO \"sec_user\" VALUES (" + (company == 7 ? 1 : 2) + ", " + company + ", '" + (company == 7 ? "budi" : "lain")
                    + "', 'rahasia-hash', 'rahasia-mfa')");
            s.execute("INSERT INTO \"sec_session\" VALUES (" + company + ", " + company + ", 'rahasia-token')");
        }
    }

    static void execute(DataSource db, String... sql) throws SQLException {
        try (Connection c = db.getConnection(); Statement s = c.createStatement()) {
            for (String each : sql) s.execute(each);
        }
    }

    static DataSource database() {
        JdbcDataSource db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return db;
    }

    static RoutedTenant tenant(String key) {
        RegistryTenant tenant = new RegistryTenant();
        tenant.setTenantKey(key);
        tenant.setOnivTenantId("01M9SWEEK98DV3SVT9CEW8FTHT");
        tenant.setStatus("ACTIVE");
        return new RoutedTenant(tenant, null);
    }
}
