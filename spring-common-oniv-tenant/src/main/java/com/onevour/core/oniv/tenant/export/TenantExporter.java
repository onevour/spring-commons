package com.onevour.core.oniv.tenant.export;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.Tier;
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
import java.time.Duration;
import java.time.Instant;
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
 * Ekspor data tenant untuk pelanggan: satu atau beberapa ZIP (part) di {@link TenantExportStorage} berisi
 * <ul>
 * <li>{@code tables/NNN-<tabel>.csv}: semua baris tenant (syarat baris sama dengan purge, {@link TenantDataMover#tables}),
 * UTF-8 dengan BOM supaya terbaca Excel, baris baru CRLF, nilai biner base64. Tabel yang melewati batas part berlanjut di
 * part berikutnya sebagai {@code tables/NNN-<tabel>-2.csv} (header diulang);</li>
 * <li>{@code files/<store>/<key>}: file lampiran tenant (bila aplikasi menyediakan {@link TenantFileStore#open});</li>
 * <li>{@code manifest.json} (di part terakhir): daftar part, tabel, kolom, jumlah baris, mode konsistensi tiap tabel,
 * tabel / kolom rahasia yang dikecualikan.</li>
 * </ul>
 * Ditulis stream (per chunk keyset {@value TenantRowReader#CHUNK} baris, tidak dikumpulkan di memori). Part baru dimulai
 * bila part sekarang mencapai {@link ExportOptions#getPartBytes()}; ekspor berhenti dengan {@link ExportTooLargeException}
 * bila total melewati {@link ExportOptions#getMaxBytes()}. Konsistensi baca: {@link ExportConsistency}; transaksi snapshot
 * tidak pernah terbuka lebih lama dari {@link #setSnapshotMaxDuration} dan tiap statement dibatasi
 * {@link #setStatementTimeout}.
 */
@Slf4j
public class TenantExporter {

    /** 2 = part ZIP + konsistensi per tabel di manifest */
    public static final int FORMAT = 2;

    private final DatabaseDialect dialect;

    private final TenantDataMover mover;

    private final TenantExportStorage storage;

    private final String application;

    private final Clock clock;

    private final ObjectMapper json = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    /** batas total baku; <= 0 = tanpa batas */
    private final long maxBytes;

    private final ExportConsistency consistency;

    /** ukuran part baku; <= 0 = satu file */
    private long partBytes;

    /** AUTO memakai SNAPSHOT di database bersama hanya bila perkiraan tenant di bawah ini */
    private long snapshotMaxBytes = 256L * 1024 * 1024;

    /** umur maksimal satu transaksi snapshot sebelum sisa tabel dibaca per chunk */
    private Duration snapshotMaxDuration = Duration.ofMinutes(5);

    /** batas satu statement; null = tanpa batas */
    private Duration statementTimeout = Duration.ofMinutes(10);

    public TenantExporter(DatabaseDialect dialect, TenantDataMover mover, TenantExportStorage storage, String application, Clock clock) {
        this(dialect, mover, storage, application, clock, 0, true);
    }

    /** snapshot true = {@link ExportConsistency#AUTO}, false = {@link ExportConsistency#CHUNK} (konfigurasi 2.7.x) */
    public TenantExporter(DatabaseDialect dialect, TenantDataMover mover, TenantExportStorage storage, String application, Clock clock,
                          long maxBytes, boolean snapshot) {
        this(dialect, mover, storage, application, clock, maxBytes, snapshot ? ExportConsistency.AUTO : ExportConsistency.CHUNK);
    }

    public TenantExporter(DatabaseDialect dialect, TenantDataMover mover, TenantExportStorage storage, String application, Clock clock,
                          long maxBytes, ExportConsistency consistency) {
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.mover = Objects.requireNonNull(mover, "mover");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.application = Objects.requireNonNull(application, "application");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.maxBytes = maxBytes;
        this.consistency = Objects.requireNonNull(consistency, "consistency");
    }

    public long getMaxBytes() {
        return maxBytes;
    }

    public long getPartBytes() {
        return partBytes;
    }

    public void setPartBytes(long partBytes) {
        this.partBytes = partBytes;
    }

    public void setSnapshotMaxBytes(long snapshotMaxBytes) {
        this.snapshotMaxBytes = snapshotMaxBytes;
    }

    public void setSnapshotMaxDuration(Duration snapshotMaxDuration) {
        this.snapshotMaxDuration = Objects.requireNonNull(snapshotMaxDuration, "snapshotMaxDuration");
    }

    public void setStatementTimeout(Duration statementTimeout) {
        this.statementTimeout = statementTimeout;
    }

    public TenantExportStorage getStorage() {
        return storage;
    }

    /** folder semua ekspor tenant (dihapus saat purge) */
    public String prefix(String tenantKey) {
        return "exports/" + application + "/" + tenantKey;
    }

    /** key part pertama (juga satu-satunya part pada ekspor kecil) */
    public String key(String tenantKey, String exportId) {
        return part(tenantKey, exportId, 1);
    }

    /**
     * key part ke-n (1 = {@code <id>.zip}, berikutnya {@code <id>.part<n>.zip}). Titik tidak boleh di export_id, jadi
     * part ekspor satu tidak pernah sama dengan file ekspor lain (mis. {@code abc-2.zip} milik export_id {@code abc-2}).
     */
    public String part(String tenantKey, String exportId, int part) {
        return prefix(tenantKey) + "/" + file(exportId, part);
    }

    /** nama file unduhan part ke-n di oniv: &lt;nama&gt;.zip, part berikutnya &lt;nama&gt;-partN.zip */
    public static String downloadName(String fileName, int part) {
        return fileName + (part > 1 ? "-part" + part : "") + ".zip";
    }

    /** nama internal part: &lt;id&gt;.zip, part berikutnya &lt;id&gt;.partN.zip */
    public static String file(String exportId, int part) {
        if (part < 1) throw new IllegalArgumentException("part mulai dari 1");
        return exportId + (part == 1 ? "" : ".part" + part) + ".zip";
    }

    /** semua key part ekspor */
    public List<String> parts(String tenantKey, String exportId, int count) {
        List<String> keys = new ArrayList<>();
        for (int i = 1; i <= Math.max(1, count); i++) keys.add(part(tenantKey, exportId, i));
        return keys;
    }

    /** konsistensi yang dipakai untuk tenant ini (AUTO diputuskan di sini) */
    ExportConsistency resolve(RoutedTenant tenant, Long estimateBytes) {
        if (consistency != ExportConsistency.AUTO) return consistency;
        boolean dedicated = tenant.getPlacement() != null && tenant.getPlacement().getTier() != null
                && tenant.getPlacement().getTier() != Tier.SHARED;
        if (dedicated) return ExportConsistency.SNAPSHOT;
        if (estimateBytes != null && estimateBytes <= snapshotMaxBytes) return ExportConsistency.SNAPSHOT;
        return ExportConsistency.TABLE;
    }

    /** ekspor dengan batas baku aplikasi */
    public Result export(DataSource dataSource, RoutedTenant tenant, String exportId, ExportExclusions excluded,
                         Consumer<Consumer<TenantFile>> files, TenantFileStore fileStore, Runnable heartbeat) {
        return export(dataSource, tenant, exportId, excluded, files, fileStore, heartbeat, new ExportOptions(maxBytes, partBytes, null));
    }

    /**
     * tulis ZIP ekspor.
     *
     * @param files     daftar file tenant (mis. {@code sink -> seeder.purgeFiles(ds, tenant, sink)}); null = tanpa file
     * @param fileStore pembaca isi file; null = tanpa file
     * @param heartbeat dipanggil tiap chunk / file; boleh melempar untuk menghentikan ekspor (batas waktu, pelari lain)
     */
    public Result export(DataSource dataSource, RoutedTenant tenant, String exportId, ExportExclusions excluded,
                         Consumer<Consumer<TenantFile>> files, TenantFileStore fileStore, Runnable heartbeat, ExportOptions options) {
        String tenantKey = tenant.getTenantKey();
        ExportConsistency mode = resolve(tenant, options.getEstimateBytes());
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("format", FORMAT);
        manifest.put("export_id", exportId);
        manifest.put("application", application);
        manifest.put("tenant_key", tenantKey);
        manifest.put("oniv_tenant_id", tenant.getTenant().getOnivTenantId());
        manifest.put("created_at", clock.instant().toString());
        manifest.put("consistency", mode.name());
        manifest.put("note", note(mode));
        Map<String, Object> skipped = new LinkedHashMap<>();
        skipped.put("tables", new ArrayList<>(excluded.getTables()));
        skipped.put("columns", excluded.getColumns());
        manifest.put("excluded", skipped);
        List<Map<String, Object>> tables = new ArrayList<>();
        manifest.put("tables", tables);
        Result result = new Result(key(tenantKey, exportId));
        ZipParts zip = new ZipParts(n -> part(tenantKey, exportId, n), options.getPartBytes(), options.getMaxBytes());
        try {
            zip.open();
            try (Connection connection = dataSource.getConnection()) {
                Reads reads = new Reads(connection, mode);
                try {
                    reads.start();
                    if (mode == ExportConsistency.SNAPSHOT && !reads.exportSnapshot
                            || mode == ExportConsistency.TABLE && !reads.probe()) {
                        manifest.put("consistency", ExportConsistency.CHUNK.name());
                        manifest.put("note", note(ExportConsistency.CHUNK));
                    }
                    TenantRowReader reader = new TenantRowReader(dialect, mover, reads::chunkEnd);
                    mover.prepare(connection);
                    List<TenantTable> list = new ArrayList<>(mover.tables(connection, tenant, MovePurpose.PURGE));
                    reads.afterList();
                    int position = 0;
                    Set<String> seen = new LinkedHashSet<>();
                    for (TenantTable table : list) {
                        // ** satu tabel bisa muncul beberapa kali di daftar purge (urutan hapus); diekspor sekali
                        if (excluded.excludesTable(table.getName()) || !seen.add(table.getName().toLowerCase(Locale.ROOT))) continue;
                        zip.nextIfFull();
                        reads.beginTable();
                        Map<String, Object> entry = table(connection, reader, zip, table, ++position, excluded, heartbeat);
                        entry.put("consistency", reads.endTable());
                        tables.add(entry);
                        result.rows += ((Number) entry.get("rows")).longValue();
                    }
                } finally {
                    reads.finish();
                }
                if (reads.downgraded) {
                    manifest.put("note", manifest.get("note") + " Transaksi baca melewati " + snapshotMaxDuration.toMinutes()
                            + " menit, sebagian tabel dibaca per 10.000 baris (lihat consistency tiap tabel).");
                }
            }
            result.tables = tables.size();
            if (files != null && fileStore != null) manifest.put("files", files(zip, files, fileStore, result, heartbeat));
            List<Map<String, Object>> partList = new ArrayList<>();
            manifest.put("parts", partList);
            for (int i = 1; i <= zip.part; i++) {
                Map<String, Object> each = new LinkedHashMap<>();
                each.put("part", i);
                each.put("file", options.getFileName() == null ? file(exportId, i) : downloadName(options.getFileName(), i));
                partList.add(each);
            }
            zip.out().putNextEntry(new ZipEntry("manifest.json"));
            zip.out().write(json.writeValueAsBytes(manifest));
            zip.out().closeEntry();
            zip.close();
            result.bytes = zip.total();
            result.parts = zip.part;
        } catch (SQLException | IOException e) {
            zip.abort();
            deleteQuietly(zip.keys);
            if (noSpace(e)) throw new ExportNoSpaceException("disk tempat ekspor penuh saat menulis: " + e.getMessage(), e);
            throw new IllegalStateException("ekspor tenant " + tenantKey + " gagal: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            zip.abort();
            deleteQuietly(zip.keys);
            if (!(e instanceof ExportNoSpaceException) && noSpace(e)) {
                throw new ExportNoSpaceException("disk tempat ekspor penuh saat menulis: " + e.getMessage(), e);
            }
            throw e;
        }
        log.info("ekspor tenant {} siap: {} baris, {} tabel, {} file, {} byte, {} part, {} ({})", tenantKey, result.rows, result.tables,
                result.files, result.bytes, result.parts, mode, result.getKey());
        return result;
    }

    private static String note(ExportConsistency mode) {
        String secrets = "Kolom rahasia (kata sandi, token, sesi, kunci) tidak ikut.";
        switch (mode) {
            case SNAPSHOT:
                return "Semua tabel dibaca dalam satu snapshot transaksi: konsisten antar tabel pada saat ekspor dimulai. " + secrets;
            case TABLE:
                return "Tiap tabel dibaca dalam snapshot sendiri: isi satu tabel konsisten, antar tabel bisa berbeda beberapa saat bila "
                        + "data berubah selama ekspor (dipilih untuk data besar supaya database bersama tidak tertahan). " + secrets;
            default:
                return "Tabel dibaca bergantian per 10.000 baris; data yang berubah selama ekspor bisa tidak konsisten. " + secrets;
        }
    }

    /** IOException karena disk / kuota penuh */
    private static boolean noSpace(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = t.getMessage();
            if (message != null && (message.contains("No space left") || message.contains("Disk quota exceeded")
                    || message.contains("There is not enough space"))) return true;
        }
        return false;
    }

    /**
     * transaksi baca ekspor. SNAPSHOT: satu snapshot untuk semua tabel; TABLE: snapshot per tabel; CHUNK: commit tiap chunk.
     * Snapshot yang lebih tua dari {@link #snapshotMaxDuration} diakhiri di batas chunk: sisa tabel itu per chunk, tabel
     * berikutnya kembali ke snapshot per tabel.
     */
    private final class Reads {
        private final Connection connection;
        private final ExportConsistency mode;
        private boolean auto;
        private boolean readOnly;
        private int isolation;
        /** snapshot ekspor (mode SNAPSHOT) masih terbuka */
        private boolean exportSnapshot;
        /** snapshot tabel sekarang terbuka */
        private boolean tableSnapshot;
        private Instant openedAt;
        /** konsistensi tabel sekarang untuk manifest */
        private ExportConsistency current;
        private boolean downgraded;
        private boolean timeoutSet;
        /** engine menolak snapshot sekali = tidak dicoba lagi per tabel */
        private boolean unavailable;

        Reads(Connection connection, ExportConsistency mode) {
            this.connection = connection;
            this.mode = mode;
        }

        void start() throws SQLException {
            auto = connection.getAutoCommit();
            readOnly = connection.isReadOnly();
            isolation = connection.getTransactionIsolation();
            if (statementTimeout != null) timeoutSet = executeQuietly(dialect.statementTimeout(statementTimeout));
            connection.setAutoCommit(false);
            execute(connection, dialect.beforeMove());
            if (mode == ExportConsistency.SNAPSHOT) exportSnapshot = beginSnapshot();
        }

        /** TABLE: coba sekali apakah engine menerima snapshot (H2 / engine lama tidak) */
        boolean probe() throws SQLException {
            if (!beginSnapshot()) return false;
            endSnapshot();
            return true;
        }

        /** daftar tabel sudah dibaca */
        void afterList() throws SQLException {
            if (!exportSnapshot) connection.commit();
        }

        void beginTable() throws SQLException {
            if (exportSnapshot && expired()) endExportSnapshot();
            if (exportSnapshot) {
                current = ExportConsistency.SNAPSHOT;
                return;
            }
            boolean perTable = mode == ExportConsistency.TABLE || (mode == ExportConsistency.SNAPSHOT && downgraded);
            tableSnapshot = perTable && !unavailable && beginSnapshot();
            current = tableSnapshot ? ExportConsistency.TABLE : ExportConsistency.CHUNK;
        }

        /** akhir satu chunk: commit bila tidak dalam snapshot; snapshot yang terlalu tua diakhiri di sini */
        void chunkEnd(Connection ignored) throws SQLException {
            if (exportSnapshot) {
                if (expired()) {
                    endExportSnapshot();
                    current = ExportConsistency.CHUNK;
                }
                return;
            }
            if (tableSnapshot) {
                if (!expired()) return;
                endSnapshot();
                tableSnapshot = false;
                downgraded = true;
                current = ExportConsistency.CHUNK;
                log.info("ekspor: snapshot tabel melewati {} menit, sisa tabel dibaca per chunk", snapshotMaxDuration.toMinutes());
                return;
            }
            connection.commit();
        }

        String endTable() throws SQLException {
            if (tableSnapshot) {
                endSnapshot();
                tableSnapshot = false;
            }
            return current.name();
        }

        void finish() throws SQLException {
            try {
                // ** hanya membaca: snapshot diakhiri tanpa perubahan
                connection.rollback();
                execute(connection, dialect.afterMove());
                connection.setAutoCommit(auto);
                connection.setReadOnly(readOnly);
                connection.setTransactionIsolation(isolation);
            } finally {
                if (timeoutSet) executeQuietly(dialect.resetStatementTimeout());
            }
        }

        private boolean expired() {
            return openedAt != null && Duration.between(openedAt, clock.instant()).compareTo(snapshotMaxDuration) > 0;
        }

        private void endExportSnapshot() throws SQLException {
            endSnapshot();
            exportSnapshot = false;
            downgraded = true;
            log.info("ekspor: snapshot melewati {} menit, tabel berikutnya dibaca dengan snapshot per tabel", snapshotMaxDuration.toMinutes());
        }

        /** mulai transaksi snapshot read-only; engine menolak = false (baca per chunk) */
        private boolean beginSnapshot() {
            try {
                connection.commit();
                connection.setReadOnly(true);
                connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                if (dialect instanceof com.onevour.core.oniv.tenant.dialect.MariaDbDialect) {
                    try (Statement statement = connection.createStatement()) {
                        statement.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY");
                    }
                }
                openedAt = clock.instant();
                return true;
            } catch (SQLException e) {
                log.warn("ekspor: snapshot konsisten tidak tersedia, dibaca per chunk: {}", e.getMessage());
                try {
                    connection.rollback();
                    connection.setReadOnly(readOnly);
                    connection.setTransactionIsolation(isolation);
                } catch (SQLException ignored) {
                    // ** koneksi tetap dipakai dalam mode per chunk
                }
                openedAt = null;
                unavailable = true;
                return false;
            }
        }

        private void endSnapshot() throws SQLException {
            connection.rollback();
            connection.setReadOnly(readOnly);
            connection.setTransactionIsolation(isolation);
            openedAt = null;
        }

        /** perintah sesi saat autocommit; engine menolak (mis. H2) = lewati */
        private boolean executeQuietly(List<String> sql) {
            if (sql.isEmpty()) return false;
            try {
                execute(connection, sql);
                return true;
            } catch (SQLException e) {
                log.debug("ekspor: perintah sesi {} ditolak: {}", sql, e.getMessage());
                return false;
            }
        }
    }

    private Map<String, Object> table(Connection connection, TenantRowReader reader, ZipParts zip, TenantTable table, int position,
                                      ExportExclusions excluded, Runnable heartbeat) throws SQLException, IOException {
        String name = table.getName();
        String base = "tables/" + String.format(Locale.ROOT, "%03d", position) + "-" + name;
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
        CsvPieces csv = new CsvPieces(zip, base, header);
        csv.begin();
        long rows = reader.read(connection, table, row -> {
            List<String> values = new ArrayList<>(indexes.size());
            for (int i = 0; i < indexes.size(); i++) values.add(value(row, indexes.get(i), types.get(i)));
            csv.row(values);
        }, heartbeat);
        csv.end();
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", name);
        entry.put("file", csv.files.get(0));
        if (csv.files.size() > 1) entry.put("files", csv.files);
        entry.put("rows", rows);
        entry.put("columns", header);
        return entry;
    }

    /** satu tabel CSV yang boleh berlanjut ke part berikutnya (header diulang di tiap potongan) */
    private static final class CsvPieces {
        /** cek ukuran part tiap sekian baris (writer menyangga, ukuran ZIP hanya naik per blok) */
        private static final int CHECK_EVERY = 500;
        private final ZipParts zip;
        private final String base;
        private final List<String> header;
        private final List<String> files = new ArrayList<>();
        private Writer writer;
        private long count;

        CsvPieces(ZipParts zip, String base, List<String> header) {
            this.zip = zip;
            this.base = base;
            this.header = header;
        }

        void begin() throws IOException {
            String file = base + (files.isEmpty() ? "" : "-" + (files.size() + 1)) + ".csv";
            files.add(file);
            zip.out().putNextEntry(new ZipEntry(file));
            // ** writer tidak ditutup: menutupnya menutup ZIP; cukup flush sebelum entri berikutnya
            writer = new OutputStreamWriter(new NonClosing(zip.out()), StandardCharsets.UTF_8);
            writer.write('\uFEFF');
            writeLine(writer, header);
        }

        void row(List<String> values) throws IOException {
            writeLine(writer, values);
            if (++count % CHECK_EVERY != 0) return;
            writer.flush();
            if (!zip.full()) return;
            end();
            zip.next();
            begin();
        }

        void end() throws IOException {
            writer.flush();
            zip.out().closeEntry();
        }
    }

    /** ZIP part demi part: part baru bila part sekarang mencapai partBytes; total dijaga terhadap maxBytes */
    private final class ZipParts {
        private final java.util.function.IntFunction<String> keyOf;
        private final long partBytes;
        private final long maxBytes;
        private final List<String> keys = new ArrayList<>();
        private CountingOutputStream raw;
        private ZipOutputStream zip;
        private int part;
        private long finished;

        ZipParts(java.util.function.IntFunction<String> keyOf, long partBytes, long maxBytes) {
            this.keyOf = keyOf;
            this.partBytes = partBytes;
            this.maxBytes = maxBytes;
        }

        void open() throws IOException {
            part++;
            String key = keyOf.apply(part);
            keys.add(key);
            raw = new CountingOutputStream(storage.create(key), this);
            zip = new ZipOutputStream(raw, StandardCharsets.UTF_8);
        }

        ZipOutputStream out() {
            return zip;
        }

        boolean full() {
            return partBytes > 0 && raw.count >= partBytes;
        }

        void nextIfFull() throws IOException {
            if (full()) next();
        }

        void next() throws IOException {
            closeCurrent();
            open();
        }

        long total() {
            return finished + (raw == null ? 0 : raw.count);
        }

        void check(long more) {
            if (maxBytes > 0 && total() + more > maxBytes) throw new ExportTooLargeException(maxBytes, null);
        }

        void close() throws IOException {
            closeCurrent();
        }

        private void closeCurrent() throws IOException {
            zip.finish();
            zip.close();
            finished += raw.count;
            raw = null;
            zip = null;
        }

        /** gagal: tutup stream tanpa menyelesaikan (file dihapus pemanggil) */
        void abort() {
            if (zip == null) return;
            try {
                zip.close();
            } catch (IOException | RuntimeException ignored) {
                // ** file setengah jadi dihapus setelah ini
            }
        }
    }

    private Map<String, Object> files(ZipParts zip, Consumer<Consumer<TenantFile>> files, TenantFileStore fileStore, Result result,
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
                zip.nextIfFull();
                zip.out().putNextEntry(new ZipEntry(entry));
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) >= 0) zip.out().write(buffer, 0, read);
                zip.out().closeEntry();
                result.files++;
            } catch (UnsupportedOperationException e) {
                // ** aplikasi tidak menyediakan pembaca file: ekspor data tanpa lampiran
                missing.add(file.getStore() + "/" + file.getKey());
            } catch (IOException e) {
                throw e;
            } catch (ExportTooLargeException e) {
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

    private void deleteQuietly(List<String> keys) {
        for (String key : keys) {
            try {
                storage.deleteAll(key);
            } catch (IOException | RuntimeException e) {
                log.warn("ekspor: file gagal {} tidak terhapus: {}", key, e.getMessage());
            }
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
        private int parts = 1;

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

        /** jumlah part ZIP; key part ke-n dari {@link TenantExporter#part} */
        public int getParts() {
            return parts;
        }
    }

    private static final class CountingOutputStream extends FilterOutputStream {
        private final ZipParts parts;
        private long count;

        CountingOutputStream(OutputStream out, ZipParts parts) {
            super(out);
            this.parts = parts;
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
            parts.check(len);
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
