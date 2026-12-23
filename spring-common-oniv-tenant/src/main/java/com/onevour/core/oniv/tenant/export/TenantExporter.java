package com.onevour.core.oniv.tenant.export;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.archive.TenantRowReader;
import com.onevour.core.oniv.tenant.dialect.DatabaseDialect;
import com.onevour.core.oniv.tenant.move.MovePurpose;
import com.onevour.core.oniv.tenant.move.TenantDataMover;
import com.onevour.core.oniv.tenant.move.TenantTable;
import com.onevour.core.oniv.tenant.provisioning.TenantFile;
import com.onevour.core.oniv.tenant.provisioning.TenantFileStore;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Ekspor data tenant untuk pelanggan: satu ZIP di {@link TenantExportStorage} berisi
 * <ul>
 * <li>{@code tables/NNN-<tabel>.csv}: semua baris tenant (syarat baris sama dengan purge, {@link TenantDataMover#tables}),
 * UTF-8 dengan BOM supaya terbaca Excel, baris baru CRLF, nilai biner base64;</li>
 * <li>{@code files/<store>/<key>}: file lampiran tenant (bila aplikasi menyediakan {@link TenantFileStore#open});</li>
 * <li>{@code manifest.json}: daftar tabel, kolom, jumlah baris, tabel / kolom rahasia yang dikecualikan.</li>
 * </ul>
 * Ditulis stream (per chunk keyset {@value TenantRowReader#CHUNK} baris, tidak dikumpulkan di memori), berhenti dengan
 * {@link ExportTooLargeException} bila ZIP melewati {@code maxBytes}. Dengan {@code snapshot} (baku) semua tabel dibaca
 * dalam satu transaksi read-only REPEATABLE READ (PostgreSQL) / START TRANSACTION WITH CONSISTENT SNAPSHOT (MariaDB):
 * konsisten antar tabel tanpa mengunci tulis (MVCC), tetapi menahan vacuum / undo selama ekspor. Tanpa snapshot (atau
 * engine menolaknya) tabel dibaca per chunk dengan transaksi pendek; manifest menyebut mode yang dipakai.
 */
@Slf4j
public class TenantExporter {

    public static final int FORMAT = 1;

    private final DatabaseDialect dialect;

    private final TenantDataMover mover;

    private final TenantExportStorage storage;

    private final String application;

    private final Clock clock;

    private final ObjectMapper json = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    /** batas ukuran ZIP; <= 0 = tanpa batas */
    private final long maxBytes;

    private final boolean snapshot;

    public TenantExporter(DatabaseDialect dialect, TenantDataMover mover, TenantExportStorage storage, String application, Clock clock) {
        this(dialect, mover, storage, application, clock, 0, true);
    }

    public TenantExporter(DatabaseDialect dialect, TenantDataMover mover, TenantExportStorage storage, String application, Clock clock,
                          long maxBytes, boolean snapshot) {
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.mover = Objects.requireNonNull(mover, "mover");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.application = Objects.requireNonNull(application, "application");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.maxBytes = maxBytes;
        this.snapshot = snapshot;
    }

    public long getMaxBytes() {
        return maxBytes;
    }

    public TenantExportStorage getStorage() {
        return storage;
    }

    /** folder semua ekspor tenant (dihapus saat purge) */
    public String prefix(String tenantKey) {
        return "exports/" + application + "/" + tenantKey;
    }

    public String key(String tenantKey, String exportId) {
        return prefix(tenantKey) + "/" + exportId + ".zip";
    }

    /**
     * tulis ZIP ekspor.
     *
     * @param files     daftar file tenant (mis. {@code sink -> seeder.purgeFiles(ds, tenant, sink)}); null = tanpa file
     * @param fileStore pembaca isi file; null = tanpa file
     * @param heartbeat dipanggil tiap chunk / file
     */
    public Result export(DataSource dataSource, RoutedTenant tenant, String exportId, ExportExclusions excluded,
                         Consumer<Consumer<TenantFile>> files, TenantFileStore fileStore, Runnable heartbeat) {
        String key = key(tenant.getTenantKey(), exportId);
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("format", FORMAT);
        manifest.put("export_id", exportId);
        manifest.put("application", application);
        manifest.put("tenant_key", tenant.getTenantKey());
        manifest.put("oniv_tenant_id", tenant.getTenant().getOnivTenantId());
        manifest.put("created_at", clock.instant().toString());
        Map<String, Object> skipped = new LinkedHashMap<>();
        skipped.put("tables", new ArrayList<>(excluded.getTables()));
        skipped.put("columns", excluded.getColumns());
        manifest.put("excluded", skipped);
        List<Map<String, Object>> tables = new ArrayList<>();
        manifest.put("tables", tables);
        Result result = new Result(key);
        try (CountingOutputStream raw = new CountingOutputStream(storage.create(key), maxBytes);
             ZipOutputStream zip = new ZipOutputStream(raw, StandardCharsets.UTF_8)) {
            try (Connection connection = dataSource.getConnection()) {
                boolean auto = connection.getAutoCommit();
                boolean readOnly = connection.isReadOnly();
                int isolation = connection.getTransactionIsolation();
                connection.setAutoCommit(false);
                execute(connection, dialect.beforeMove());
                boolean consistent = snapshot && beginSnapshot(connection);
                manifest.put("consistency", consistent ? "SNAPSHOT" : "PER_CHUNK");
                manifest.put("note", (consistent
                        ? "Semua tabel dibaca dalam satu snapshot transaksi: konsisten antar tabel pada saat ekspor dimulai. "
                        : "Tabel dibaca bergantian per 10.000 baris; data yang berubah selama ekspor bisa tidak konsisten antar tabel. ")
                        + "Kolom rahasia (kata sandi, token, sesi, kunci) tidak ikut.");
                TenantRowReader reader = new TenantRowReader(dialect, mover, !consistent);
                try {
                    mover.prepare(connection);
                    List<TenantTable> list = new ArrayList<>(mover.tables(connection, tenant, MovePurpose.PURGE));
                    if (!consistent) connection.commit();
                    int position = 0;
                    Set<String> seen = new LinkedHashSet<>();
                    for (TenantTable table : list) {
                        // ** satu tabel bisa muncul beberapa kali di daftar purge (urutan hapus); diekspor sekali
                        if (excluded.excludesTable(table.getName()) || !seen.add(table.getName().toLowerCase(Locale.ROOT))) continue;
                        Map<String, Object> entry = table(connection, reader, zip, table, ++position, excluded, heartbeat, !consistent);
                        tables.add(entry);
                        result.rows += ((Number) entry.get("rows")).longValue();
                    }
                } finally {
                    // ** hanya membaca: snapshot diakhiri tanpa perubahan
                    connection.rollback();
                    execute(connection, dialect.afterMove());
                    connection.setAutoCommit(auto);
                    if (consistent) {
                        connection.setReadOnly(readOnly);
                        connection.setTransactionIsolation(isolation);
                    }
                }
            }
            result.tables = tables.size();
            if (files != null && fileStore != null) manifest.put("files", files(zip, files, fileStore, result, heartbeat));
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(json.writeValueAsBytes(manifest));
            zip.closeEntry();
            zip.finish();
            raw.flush();
            result.bytes = raw.count;
        } catch (SQLException | IOException e) {
            deleteQuietly(key);
            throw new IllegalStateException("ekspor tenant " + tenant.getTenantKey() + " gagal: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            deleteQuietly(key);
            throw e;
        }
        log.info("ekspor tenant {} siap: {} baris, {} tabel, {} file, {} byte ({})", tenant.getTenantKey(), result.rows, result.tables,
                result.files, result.bytes, key);
        return result;
    }

    /**
     * mulai transaksi snapshot read-only; engine menolak = false (baca per chunk). Dipanggil sebelum query pertama
     * transaksi.
     */
    private boolean beginSnapshot(Connection connection) {
        try {
            connection.commit();
            connection.setReadOnly(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            if (dialect instanceof com.onevour.core.oniv.tenant.dialect.MariaDbDialect) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY");
                }
            }
            return true;
        } catch (SQLException e) {
            log.warn("ekspor: snapshot konsisten tidak tersedia, dibaca per chunk: {}", e.getMessage());
            try {
                connection.rollback();
                connection.setReadOnly(false);
            } catch (SQLException ignored) {
                // ** koneksi tetap dipakai dalam mode per chunk
            }
            return false;
        }
    }

    private Map<String, Object> table(Connection connection, TenantRowReader reader, ZipOutputStream zip, TenantTable table, int position,
                                      ExportExclusions excluded, Runnable heartbeat, boolean commit) throws SQLException, IOException {
        String name = table.getName();
        String file = "tables/" + String.format(Locale.ROOT, "%03d", position) + "-" + name + ".csv";
        List<Integer> indexes = new ArrayList<>();
        List<Integer> types = new ArrayList<>();
        List<String> header = new ArrayList<>();
        mover.prepare(connection);
        try (Statement statement = connection.createStatement();
             ResultSet empty = statement.executeQuery("SELECT * FROM " + dialect.quote(name) + " WHERE 1 = 0")) {
            ResultSetMetaData meta = empty.getMetaData();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                String column = meta.getColumnName(i);
                if (excluded.excludesColumn(name, column)) continue;
                indexes.add(i);
                types.add(meta.getColumnType(i));
                header.add(column.toLowerCase(Locale.ROOT));
            }
        }
        if (commit) connection.commit();
        zip.putNextEntry(new ZipEntry(file));
        // ** writer tidak ditutup: menutupnya menutup ZIP; cukup flush sebelum entri berikutnya
        Writer writer = new OutputStreamWriter(new NonClosing(zip), StandardCharsets.UTF_8);
        writer.write('\uFEFF');
        writeLine(writer, header);
        long rows = reader.read(connection, table, row -> {
            List<String> values = new ArrayList<>(indexes.size());
            for (int i = 0; i < indexes.size(); i++) values.add(value(row, indexes.get(i), types.get(i)));
            writeLine(writer, values);
        }, heartbeat);
        writer.flush();
        zip.closeEntry();
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", name);
        entry.put("file", file);
        entry.put("rows", rows);
        entry.put("columns", header);
        return entry;
    }

    private Map<String, Object> files(ZipOutputStream zip, Consumer<Consumer<TenantFile>> files, TenantFileStore fileStore, Result result,
                                      Runnable heartbeat) throws IOException {
        List<TenantFile> list = new ArrayList<>();
        files.accept(list::add);
        List<String> missing = new ArrayList<>();
        Set<String> written = new LinkedHashSet<>();
        for (TenantFile file : list) {
            String entry = "files/" + safe(file.getStore()) + "/" + safe(file.getKey());
            if (!written.add(entry)) continue;
            try (InputStream in = fileStore.open(file)) {
                if (in == null) {
                    missing.add(file.getStore() + "/" + file.getKey());
                    continue;
                }
                zip.putNextEntry(new ZipEntry(entry));
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) >= 0) zip.write(buffer, 0, read);
                zip.closeEntry();
                result.files++;
            } catch (UnsupportedOperationException e) {
                // ** aplikasi tidak menyediakan pembaca file: ekspor data tanpa lampiran
                missing.add(file.getStore() + "/" + file.getKey());
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                missing.add(file.getStore() + "/" + file.getKey());
                log.warn("ekspor: file {}/{} tidak terbaca: {}", file.getStore(), file.getKey(), e.getMessage());
            }
            heartbeat.run();
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("count", result.files);
        summary.put("missing", missing);
        return summary;
    }

    /** nilai CSV: biner base64, lainnya teks driver; null = kosong */
    private static String value(ResultSet row, int index, int type) throws SQLException {
        switch (type) {
            case Types.BINARY:
            case Types.VARBINARY:
            case Types.LONGVARBINARY:
            case Types.BLOB: {
                byte[] bytes = row.getBytes(index);
                return bytes == null ? "" : Base64.getEncoder().encodeToString(bytes);
            }
            default: {
                String value = row.getString(index);
                return value == null ? "" : value;
            }
        }
    }

    /** satu baris CSV RFC 4180: kutip ganda bila ada koma, kutip, atau baris baru */
    static void writeLine(Writer writer, List<String> values) throws IOException {
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) writer.write(',');
            String v = values.get(i);
            if (v.indexOf(',') >= 0 || v.indexOf('"') >= 0 || v.indexOf('\n') >= 0 || v.indexOf('\r') >= 0) {
                writer.write('"');
                writer.write(v.replace("\"", "\"\""));
                writer.write('"');
            } else {
                writer.write(v);
            }
        }
        writer.write("\r\n");
    }

    /** potongan path di ZIP tanpa ".." dan tanpa awalan "/" */
    private static String safe(String part) {
        String cleaned = part.replace('\\', '/');
        List<String> kept = new ArrayList<>();
        for (String segment : cleaned.split("/")) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) continue;
            kept.add(segment);
        }
        return kept.isEmpty() ? "_" : String.join("/", kept);
    }

    private void deleteQuietly(String key) {
        try {
            storage.deleteAll(key);
        } catch (IOException | RuntimeException e) {
            log.warn("ekspor: file gagal {} tidak terhapus: {}", key, e.getMessage());
        }
    }

    private static void execute(Connection connection, List<String> sql) throws SQLException {
        for (String each : sql) {
            try (Statement statement = connection.createStatement()) {
                statement.execute(each);
            }
        }
    }

    /** hasil ekspor */
    public static final class Result {
        private final String key;
        private long rows;
        private int tables;
        private int files;
        private long bytes;

        Result(String key) {
            this.key = key;
        }

        public String getKey() {
            return key;
        }

        public long getRows() {
            return rows;
        }

        public int getTables() {
            return tables;
        }

        public int getFiles() {
            return files;
        }

        public long getBytes() {
            return bytes;
        }
    }

    private static final class CountingOutputStream extends FilterOutputStream {
        private final long max;
        private long count;

        CountingOutputStream(OutputStream out, long max) {
            super(out);
            this.max = max;
        }

        @Override
        public void write(int b) throws IOException {
            check(1);
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            check(len);
            out.write(b, off, len);
            count += len;
        }

        private void check(int len) {
            if (max > 0 && count + len > max) throw new ExportTooLargeException(max, null);
        }
    }

    private static final class NonClosing extends FilterOutputStream {
        NonClosing(OutputStream out) {
            super(out);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
        }

        @Override
        public void close() throws IOException {
            flush();
        }
    }
}
