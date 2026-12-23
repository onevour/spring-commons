package com.onevour.core.oniv.tenant.export;

import com.onevour.core.oniv.tenant.Engine;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.move.MovePurpose;
import com.onevour.core.oniv.tenant.move.TenantDataMover;
import com.onevour.core.oniv.tenant.move.TenantTable;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Ekspor di PostgreSQL / MariaDB sungguhan: baris yang ditulis tenant di tengah ekspor tidak masuk tabel berikutnya
 * (satu snapshot). URL lewat env EXPORT_IT_URL (jdbc url ke database milik tes; tabel bernama acak); tanpa env = dilewati.
 */
class ExportSnapshotIT {

    @TempDir
    Path folder;

    @Test
    void shouldReadAllTablesFromOneSnapshotWhileTenantKeepsWriting() throws Exception {
        String url = System.getenv("EXPORT_IT_URL");
        assumeTrue(url != null && !url.isEmpty(), "EXPORT_IT_URL tidak diisi");
        boolean postgres = url.startsWith("jdbc:postgresql:");
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toLowerCase(Locale.ROOT);
        String a = "exp_a_" + suffix;
        String b = "exp_b_" + suffix;
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setMaximumPoolSize(3);
        try (HikariDataSource source = new HikariDataSource(config)) {
            // Arrange: dua tabel tenant 7; di tengah ekspor (setelah tabel pertama) tenant menambah baris ke tabel kedua
            execute(source,
                    "CREATE TABLE " + a + " (id bigint primary key, company_id bigint not null, v varchar(40))",
                    "CREATE TABLE " + b + " (id bigint primary key, company_id bigint not null, v varchar(40))",
                    "INSERT INTO " + a + " VALUES (1, 7, 'a1'), (2, 7, 'a2'), (3, 8, 'lain')",
                    "INSERT INTO " + b + " VALUES (1, 7, 'b1'), (2, 7, 'b2')");
            TenantDataMover mover = new TenantDataMover() {
                @Override
                public List<TenantTable> tables(Connection connection, RoutedTenant tenant, MovePurpose purpose) {
                    return Arrays.asList(TenantTable.rows(a, "company_id = ?", 7L), TenantTable.rows(b, "company_id = ?", 7L));
                }
            };
            AtomicBoolean written = new AtomicBoolean();
            Runnable heartbeat = () -> {
                if (written.compareAndSet(false, true)) execute(source, "INSERT INTO " + b + " VALUES (3, 7, 'baru')");
            };
            Engine engine = postgres ? Engine.POSTGRESQL : Engine.MARIADB;
            TenantExporter exporter = new TenantExporter(engine.getDialect(), mover, new LocalExportStorage(folder), "ERP",
                    Clock.systemUTC(), 0, ExportConsistency.SNAPSHOT);

            // Act
            TenantExporter.Result result = exporter.export(source, TenantExporterTest.tenant("7"), "exp-it-000001", ExportExclusions.none(),
                    null, null, heartbeat);

            // Assert: baris baru sudah di database tetapi tidak di ekspor; manifest menyebut SNAPSHOT
            Map<String, String> zip;
            try (InputStream in = new LocalExportStorage(folder).open(result.getKey())) {
                zip = TenantExporterTest.unzip(in.readAllBytes());
            }
            assertThat(written).isTrue();
            assertThat(zip.get("tables/002-" + b + ".csv")).contains("b1").contains("b2").doesNotContain("baru");
            assertThat(zip.get("tables/001-" + a + ".csv")).doesNotContain("lain");
            assertThat(zip.get("manifest.json")).contains("\"consistency\" : \"SNAPSHOT\"");
            assertThat(result.getRows()).isEqualTo(4);
        }
    }

    @Test
    void shouldReadEachTableInItsOwnSnapshotForLargeTenantsOnSharedDatabase() throws Exception {
        String url = System.getenv("EXPORT_IT_URL");
        assumeTrue(url != null && !url.isEmpty(), "EXPORT_IT_URL tidak diisi");
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toLowerCase(Locale.ROOT);
        String a = "exp_ta_" + suffix;
        String b = "exp_tb_" + suffix;
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setMaximumPoolSize(3);
        try (HikariDataSource source = new HikariDataSource(config)) {
            // Arrange: tenant besar (perkiraan 1 GB) di database bersama: AUTO = TABLE; tenant menulis tabel kedua setelah tabel pertama
            execute(source,
                    "CREATE TABLE " + a + " (id bigint primary key, company_id bigint not null, v varchar(40))",
                    "CREATE TABLE " + b + " (id bigint primary key, company_id bigint not null, v varchar(40))",
                    "INSERT INTO " + a + " VALUES (1, 7, 'a1')",
                    "INSERT INTO " + b + " VALUES (1, 7, 'b1')");
            TenantDataMover mover = new TenantDataMover() {
                @Override
                public List<TenantTable> tables(Connection connection, RoutedTenant tenant, MovePurpose purpose) {
                    return Arrays.asList(TenantTable.rows(a, "company_id = ?", 7L), TenantTable.rows(b, "company_id = ?", 7L));
                }
            };
            AtomicBoolean written = new AtomicBoolean();
            Runnable heartbeat = () -> {
                if (written.compareAndSet(false, true)) execute(source, "INSERT INTO " + b + " VALUES (2, 7, 'baru')");
            };
            TenantExporter exporter = new TenantExporter(Engine.POSTGRESQL.getDialect(), mover, new LocalExportStorage(folder), "ERP",
                    Clock.systemUTC(), 0, ExportConsistency.AUTO);
            assumeTrue(url.startsWith("jdbc:postgresql:"), "uji ini untuk PostgreSQL");

            // Act
            TenantExporter.Result result = exporter.export(source, TenantExporterTest.tenant("7"), "exp-it-000002", ExportExclusions.none(),
                    null, null, heartbeat, new ExportOptions(0, 0, 1024L * 1024 * 1024));

            // Assert: tabel kedua dibaca di snapshot baru (baris baru ikut); manifest menyebut TABLE per tabel
            Map<String, String> zip;
            try (InputStream in = new LocalExportStorage(folder).open(result.getKey())) {
                zip = TenantExporterTest.unzip(in.readAllBytes());
            }
            assertThat(zip.get("tables/002-" + b + ".csv")).contains("b1").contains("baru");
            assertThat(zip.get("manifest.json")).contains("\"consistency\" : \"TABLE\"").doesNotContain("\"consistency\" : \"SNAPSHOT\"");
        }
    }

    @Test
    void shouldEndSnapshotThatOutlivesLimitAndContinuePerChunk() throws Exception {
        String url = System.getenv("EXPORT_IT_URL");
        assumeTrue(url != null && url.startsWith("jdbc:postgresql:"), "EXPORT_IT_URL PostgreSQL tidak diisi");
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8).toLowerCase(Locale.ROOT);
        String a = "exp_sa_" + suffix;
        String b = "exp_sb_" + suffix;
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setMaximumPoolSize(1);
        try (HikariDataSource source = new HikariDataSource(config)) {
            // Arrange: SNAPSHOT dengan batas 5 menit; jam maju 10 menit di chunk tabel pertama
            execute(source,
                    "CREATE TABLE " + a + " (id bigint primary key, company_id bigint not null)",
                    "CREATE TABLE " + b + " (id bigint primary key, company_id bigint not null)",
                    "INSERT INTO " + a + " VALUES (1, 7)", "INSERT INTO " + b + " VALUES (1, 7)");
            String[] timeoutDuring = new String[1];
            TenantDataMover mover = new TenantDataMover() {
                @Override
                public List<TenantTable> tables(Connection connection, RoutedTenant tenant, MovePurpose purpose) {
                    try (Statement s = connection.createStatement(); java.sql.ResultSet r = s.executeQuery("SHOW statement_timeout")) {
                        r.next();
                        timeoutDuring[0] = r.getString(1);
                    } catch (java.sql.SQLException e) {
                        throw new IllegalStateException(e);
                    }
                    return Arrays.asList(TenantTable.rows(a, "company_id = ?", 7L), TenantTable.rows(b, "company_id = ?", 7L));
                }
            };
            java.util.concurrent.atomic.AtomicLong now = new java.util.concurrent.atomic.AtomicLong(1_000_000L);
            Clock clock = new Clock() {
                @Override
                public java.time.ZoneId getZone() {
                    return java.time.ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(java.time.ZoneId zone) {
                    return this;
                }

                @Override
                public java.time.Instant instant() {
                    return java.time.Instant.ofEpochMilli(now.get());
                }
            };
            Runnable heartbeat = () -> now.addAndGet(java.time.Duration.ofMinutes(10).toMillis());
            TenantExporter exporter = new TenantExporter(Engine.POSTGRESQL.getDialect(), mover, new LocalExportStorage(folder), "ERP",
                    clock, 0, ExportConsistency.SNAPSHOT);

            // Act
            TenantExporter.Result result = exporter.export(source, TenantExporterTest.tenant("7"), "exp-it-000003", ExportExclusions.none(),
                    null, null, heartbeat);

            // Assert: snapshot ekspor diakhiri setelah tabel pertama, tabel kedua dengan snapshot sendiri; statement_timeout aktif
            // selama ekspor dan kembali baku sesudahnya
            Map<String, String> zip;
            try (InputStream in = new LocalExportStorage(folder).open(result.getKey())) {
                zip = TenantExporterTest.unzip(in.readAllBytes());
            }
            assertThat(zip.get("manifest.json")).contains("melewati 5 menit").contains("\"consistency\" : \"TABLE\"");
            assertThat(timeoutDuring[0]).isEqualTo("10min");
            try (Connection c = source.getConnection(); Statement s = c.createStatement();
                 java.sql.ResultSet r = s.executeQuery("SHOW statement_timeout")) {
                r.next();
                assertThat(r.getString(1)).isEqualTo("0");
                assertThat(c.isReadOnly()).isFalse();
            }
        }
    }

    private static void execute(HikariDataSource source, String... sql) {
        try (Connection c = source.getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(true);
            for (String line : sql) s.execute(line);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
