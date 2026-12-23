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
                    Clock.systemUTC(), 0, true);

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

    private static void execute(HikariDataSource source, String... sql) {
        try (Connection c = source.getConnection(); Statement s = c.createStatement()) {
            c.setAutoCommit(true);
            for (String line : sql) s.execute(line);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
