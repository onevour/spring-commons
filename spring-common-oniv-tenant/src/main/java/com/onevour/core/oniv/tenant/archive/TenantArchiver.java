package com.onevour.core.oniv.tenant.archive;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.dialect.DatabaseDialect;
import com.onevour.core.oniv.tenant.move.LockRetry;
import com.onevour.core.oniv.tenant.move.MovePurpose;
import com.onevour.core.oniv.tenant.move.TenantCursor;
import com.onevour.core.oniv.tenant.move.TenantDataMover;
import com.onevour.core.oniv.tenant.move.TenantTable;
import com.onevour.core.oniv.tenant.provisioning.TenantFile;
import com.onevour.core.oniv.tenant.provisioning.TenantFileStore;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * Arsip tenant sebelum purge (prod) dan pemulihannya. Sama di semua aplikasi; tabel dari
 * {@code TenantDataMover.tables(.., PURGE)} (urut induk dulu).
 * <p>
 * Isi arsip di storage, di bawah {@code <aplikasi>/<tenant>/<archive_id>/}:
 * <ul>
 * <li>{@code rows/NNN-<tabel>.jsonl.gz.enc}: satu baris JSON per baris tabel, gzip, lalu AES-256-GCM bersegmen
 * ({@link SegmentedGcm}). Dibaca per chunk keyset primary key (transaksi pendek); tabel tanpa primary key lewat satu
 * cursor. Tidak ada baris yang dikumpulkan di memori;</li>
 * <li>{@code files/<store>/<key>.enc}: file storage aplikasi, ditulis worker antrean file sebelum file asal dihapus;</li>
 * <li>{@code manifest.json}: tenant, kolom per tabel, jumlah baris, SHA-256 per file, kunci data terbungkus (Vault).</li>
 * </ul>
 * Setelah ditulis tiap file dibaca ulang: hash dan jumlah baris harus sama dengan sumber, baru purge boleh menghapus.
 */
@Slf4j
public class TenantArchiver {

    public static final int CHUNK = 10_000;
    private static final int INSERT_BATCH = 500;
    private static final String BINARY = "$b64";
    private static final DateTimeFormatter ID = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC);

    private final DatabaseDialect dialect;
    private final TenantDataMover mover;
    private final TenantArchiveStorage storage;
    private final ArchiveKeys keys;
    private final ArchiveStore store;
    private final String application;
    private final Duration retention;
    private final Clock clock;
    private final LockRetry.Sleeper sleeper;
    /** sumber tidak ditutup Jackson: sisa ciphertext tetap dibaca untuk hash */
    private final ObjectMapper json = new ObjectMapper().disable(com.fasterxml.jackson.core.JsonParser.Feature.AUTO_CLOSE_SOURCE);
    /** kunci data terbuka per arsip, untuk worker file (tidak memanggil Vault per file) */
    private final Map<String, byte[]> openKeys = new ConcurrentHashMap<>();

    public TenantArchiver(DatabaseDialect dialect, TenantDataMover mover, TenantArchiveStorage storage, ArchiveKeys keys,
                          ArchiveStore store, String application, Duration retention, Clock clock) {
        this(dialect, mover, storage, keys, store, application, retention, clock, LockRetry.THREAD);
    }

    TenantArchiver(DatabaseDialect dialect, TenantDataMover mover, TenantArchiveStorage storage, ArchiveKeys keys,
                   ArchiveStore store, String application, Duration retention, Clock clock, LockRetry.Sleeper sleeper) {
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.mover = Objects.requireNonNull(mover, "mover");
        this.storage = Objects.requireNonNull(storage, "storage");
        this.keys = Objects.requireNonNull(keys, "keys");
        this.store = Objects.requireNonNull(store, "store");
        this.application = application == null || application.trim().isEmpty() ? "app" : application.trim().toLowerCase(Locale.ROOT);
        this.retention = retention;
        this.clock = clock;
    }

    public Duration getRetention() {
        return retention;
    }

    public ArchiveStore getStore() {
        return store;
    }

    public TenantArchiveStorage getStorage() {
        return storage;
    }

    /**
     * tulis arsip semua baris tenant, verifikasi, lalu tandai READY.
     *
     * @param heartbeat dipanggil tiap chunk (job purge tetap hidup)
     */
    public ArchiveStore.Archive archive(DataSource dataSource, RoutedTenant tenant, Runnable heartbeat) {
        long now = clock.millis();
        String archiveId = tenant.getTenantKey() + "-" + ID.format(clock.instant());
        ArchiveKeys.DataKey key = keys.generate();
        ArchiveStore.Archive archive = new ArchiveStore.Archive();
        archive.setArchiveId(archiveId);
        archive.setTenantKey(tenant.getTenantKey());
        archive.setOnivTenantId(tenant.getTenant().getOnivTenantId());
        archive.setPrefix(application + "/" + tenant.getTenantKey() + "/" + archiveId);
        archive.setWrappedKey(key.getWrapped());
        archive.setStatus(ArchiveStore.WRITING);
        archive.setCreatedAt(now);
        archive.setExpiresAt(now + retention.toMillis());
        store.create(archive);
        openKeys.put(archiveId, key.getPlaintext());

        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("format", 1);
        manifest.put("archive_id", archiveId);
        manifest.put("application", application);
        manifest.put("tenant_key", tenant.getTenantKey());
        manifest.put("oniv_tenant_id", archive.getOnivTenantId());
        manifest.put("created_at", clock.instant().toString());
        manifest.put("expires_at", java.time.Instant.ofEpochMilli(archive.getExpiresAt()).toString());
        manifest.put("cipher", "AES-256-GCM-SEG");
        manifest.put("wrapped_key", key.getWrapped());
        List<Map<String, Object>> tables = new ArrayList<>();
        manifest.put("tables", tables);
        long total = 0;
        try (Connection connection = dataSource.getConnection()) {
            boolean auto = connection.getAutoCommit();
            connection.setAutoCommit(false);
            execute(connection, dialect.beforeMove());
            try {
                mover.prepare(connection);
                List<TenantTable> list = new ArrayList<>(mover.tables(connection, tenant, MovePurpose.PURGE));
                connection.commit();
                manifest.put("schema_version", schemaVersion(connection));
                int position = 0;
                for (TenantTable table : list) {
                    Map<String, Object> entry = archiveTable(connection, table, archive.getPrefix(), ++position, key.getPlaintext(), heartbeat);
                    tables.add(entry);
                    total += ((Number) entry.get("rows")).longValue();
                }
            } finally {
                execute(connection, dialect.afterMove());
                connection.setAutoCommit(auto);
            }
            try (OutputStream out = storage.create(archive.getPrefix() + "/manifest.json")) {
                json.writerWithDefaultPrettyPrinter().writeValue(out, manifest);
            }
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("arsip tenant " + tenant.getTenantKey() + " gagal: " + e.getMessage(), e);
        }
        store.ready(archiveId, total);
        archive.setStatus(ArchiveStore.READY);
        archive.setRowsTotal(total);
        log.info("arsip tenant {} siap: {} baris, {} tabel, {} (kedaluwarsa {})", tenant.getTenantKey(), total, tables.size(),
                archive.getPrefix(), manifest.get("expires_at"));
        return archive;
    }

    private Map<String, Object> archiveTable(Connection connection, TenantTable table, String prefix, int position, byte[] key,
                                             Runnable heartbeat) throws SQLException, IOException {
        String name = table.getName();
        String file = prefix + "/rows/" + String.format(Locale.ROOT, "%03d", position) + "-" + name + ".jsonl.gz.enc";
        mover.prepare(connection);
        long expected = count(connection, table);
        List<String> pk = primaryKey(connection, name);
        connection.commit();
        MessageDigest sha = sha256();
        List<Map<String, String>> columns = new ArrayList<>();
        long written;
        try (OutputStream raw = storage.create(file);
             DigestOutputStream digest = new DigestOutputStream(raw, sha);
             OutputStream sealed = SegmentedGcm.encrypt(digest, key);
             GZIPOutputStream gzip = new GZIPOutputStream(sealed, 64 * 1024);
             Writer writer = new OutputStreamWriter(gzip, StandardCharsets.UTF_8);
             JsonGenerator generator = new JsonFactory().createGenerator(writer)) {
            generator.setRootValueSeparator(new com.fasterxml.jackson.core.io.SerializedString("\n"));
            RowWriter rows = new RowWriter(generator, columns);
            written = pk.isEmpty() ? scan(connection, table, rows) : keyset(connection, table, pk, rows, heartbeat);
            generator.writeRaw('\n');
        }
        if (written != expected) {
            throw new IllegalStateException("arsip tabel " + name + ": " + written + " baris ditulis, sumber " + expected);
        }
        String hash = hex(sha.digest());
        long read = verify(file, key, hash);
        if (read != expected) {
            throw new IllegalStateException("arsip tabel " + name + " rusak: dibaca ulang " + read + " baris, sumber " + expected);
        }
        heartbeat.run();
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", name);
        entry.put("file", file.substring(prefix.length() + 1));
        entry.put("rows", written);
        entry.put("sha256", hash);
        entry.put("columns", columns);
        return entry;
    }

    /** tabel tanpa primary key: satu cursor (tenant SUSPENDED, tidak ada yang menulis) */
    private long scan(Connection connection, TenantTable table, RowWriter rows) throws SQLException {
        mover.prepare(connection);
        String sql = "SELECT * FROM " + dialect.quote(table.getName()) + where(table, null);
        long count = TenantCursor.forEach(connection, sql, table.getParams(), rows::write);
        connection.commit();
        return count;
    }

    /** per chunk {@value #CHUNK} baris urut primary key, satu transaksi pendek per chunk (tidak menahan vacuum / undo) */
    private long keyset(Connection connection, TenantTable table, List<String> pk, RowWriter rows, Runnable heartbeat)
            throws SQLException {
        StringBuilder order = new StringBuilder();
        StringBuilder tuple = new StringBuilder();
        StringBuilder marks = new StringBuilder();
        for (String column : pk) {
            if (order.length() > 0) {
                order.append(", ");
                tuple.append(", ");
                marks.append(", ");
            }
            order.append(dialect.quote(column));
            tuple.append(dialect.quote(column));
            marks.append('?');
        }
        String after = "(" + tuple + ") > (" + marks + ")";
        Object[] last = null;
        long total = 0;
        while (true) {
            String sql = "SELECT * FROM " + dialect.quote(table.getName()) + where(table, last == null ? null : after)
                    + " ORDER BY " + order + " LIMIT ?";
            List<Object> params = new ArrayList<>(table.getParams());
            if (last != null) Collections.addAll(params, last);
            params.add(CHUNK);
            mover.prepare(connection);
            Object[][] tail = new Object[1][];
            long chunk = TenantCursor.forEach(connection, sql, params, row -> {
                rows.write(row);
                Object[] values = new Object[pk.size()];
                for (int i = 0; i < pk.size(); i++) values[i] = row.getObject(pk.get(i));
                tail[0] = values;
            });
            connection.commit();
            total += chunk;
            heartbeat.run();
            if (chunk < CHUNK) return total;
            last = tail[0];
        }
    }

    private static String where(TenantTable table, String extra) {
        String filter = table.getWhere();
        if (filter == null && extra == null) return "";
        if (filter == null) return " WHERE " + extra;
        if (extra == null) return " WHERE " + filter;
        return " WHERE (" + filter + ") AND " + extra;
    }

    private long count(Connection connection, TenantTable table) throws SQLException {
        long[] rows = {0};
        TenantCursor.forEach(connection, "SELECT COUNT(*) FROM " + dialect.quote(table.getName()) + where(table, null),
                table.getParams(), row -> rows[0] = row.getLong(1));
        return rows[0];
    }

    /** baca ulang dari storage: hash ciphertext dan jumlah baris JSON */
    private long verify(String file, byte[] key, String expectedHash) throws IOException {
        MessageDigest sha = sha256();
        long lines = 0;
        try (InputStream raw = storage.open(file);
             DigestInputStream digest = new DigestInputStream(raw, sha);
             BufferedReader reader = new BufferedReader(new InputStreamReader(new GZIPInputStream(SegmentedGcm.decrypt(digest, key)),
                     StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.isEmpty()) lines++;
            }
            byte[] rest = new byte[8192];
            while (digest.read(rest) >= 0) {
                // ** sisa byte (tag segmen terakhir) ikut di-hash
            }
        }
        String hash = hex(sha.digest());
        if (!hash.equals(expectedHash)) throw new IllegalStateException("hash arsip " + file + " tidak sama setelah diunggah");
        return lines;
    }

    // ---------------------------------------------------------------- file storage

    /** tujuan file storage di arsip; ditutup = file tersimpan terenkripsi */
    public OutputStream fileOutput(String archiveId, TenantFile file) throws IOException {
        ArchiveStore.Archive archive = store.find(archiveId)
                .orElseThrow(() -> new IllegalStateException("arsip " + archiveId + " tidak ada"));
        byte[] key = openKeys.computeIfAbsent(archiveId, id -> keys.unwrap(archive.getWrappedKey()));
        OutputStream out = storage.create(fileKey(archive.getPrefix(), file));
        return SegmentedGcm.encrypt(out, key);
    }

    public void fileArchived(String archiveId) {
        store.fileArchived(archiveId);
    }

    static String fileKey(String prefix, TenantFile file) {
        String key = file.getKey().startsWith("/") ? file.getKey().substring(1) : file.getKey();
        return prefix + "/files/" + file.getStore() + "/" + key + ".enc";
    }

    // ---------------------------------------------------------------- pulihkan

    /**
     * pulihkan arsip ke database tenant yang sudah dibuat ulang (tenant key sama, skema sudah dimigrasi) dan masih
     * kosong. Baris dimasukkan per {@value #INSERT_BATCH}, urut induk dulu; file storage dikembalikan lewat
     * {@link TenantFileStore#restore} bila {@code files} tidak null.
     *
     * @return jumlah baris per tabel
     */
    public Map<String, Long> restore(String archiveId, DataSource dataSource, RoutedTenant tenant, TenantFileStore files) {
        ArchiveStore.Archive archive = store.find(archiveId)
                .orElseThrow(() -> new TenantDatabaseException(404, "arsip " + archiveId + " tidak ada"));
        if (!ArchiveStore.READY.equals(archive.getStatus())) {
            throw new TenantDatabaseException(409, "arsip " + archiveId + " berstatus " + archive.getStatus() + ", tidak bisa dipulihkan");
        }
        if (!archive.getTenantKey().equals(tenant.getTenantKey())) {
            throw new TenantDatabaseException(409, "arsip " + archiveId + " milik tenant " + archive.getTenantKey());
        }
        byte[] key = keys.unwrap(archive.getWrappedKey());
        Map<String, Long> restored = new LinkedHashMap<>();
        try {
            Map<?, ?> manifest;
            try (InputStream in = storage.open(archive.getPrefix() + "/manifest.json")) {
                manifest = json.readValue(in, Map.class);
            }
            try (Connection connection = dataSource.getConnection()) {
                boolean auto = connection.getAutoCommit();
                connection.setAutoCommit(false);
                execute(connection, dialect.beforeMove());
                try {
                    requireEmpty(connection, tenant);
                    for (Object each : (List<?>) manifest.get("tables")) {
                        Map<?, ?> table = (Map<?, ?>) each;
                        String name = (String) table.get("name");
                        long rows = restoreTable(connection, name, archive.getPrefix() + "/" + table.get("file"), key,
                                (String) table.get("sha256"), (List<?>) table.get("columns"));
                        long expected = ((Number) table.get("rows")).longValue();
                        if (rows != expected) {
                            throw new IllegalStateException("pulihkan tabel " + name + ": " + rows + " baris, arsip " + expected);
                        }
                        restored.put(name, rows);
                    }
                } finally {
                    execute(connection, dialect.afterMove());
                    connection.setAutoCommit(auto);
                }
            }
            if (files != null) restoreFiles(archive.getPrefix(), key, files);
        } catch (SQLException | IOException e) {
            throw new IllegalStateException("pulihkan arsip " + archiveId + " gagal: " + e.getMessage(), e);
        }
        log.info("arsip {} dipulihkan ke tenant {}: {} tabel", archiveId, tenant.getTenantKey(), restored.size());
        return restored;
    }

    private void requireEmpty(Connection connection, RoutedTenant tenant) throws SQLException {
        mover.prepare(connection);
        for (TenantTable table : mover.tables(connection, tenant, MovePurpose.PURGE)) {
            if (table.getWhere() == null) continue;
            if (count(connection, table) > 0) {
                throw new TenantDatabaseException(409, "tenant " + tenant.getTenantKey() + " sudah berisi data di tabel "
                        + table.getName() + "; pulihkan hanya ke tenant kosong");
            }
        }
        connection.commit();
    }

    private long restoreTable(Connection connection, String name, String file, byte[] key, String hash, List<?> columns)
            throws SQLException, IOException {
        Map<String, String> target = targetColumns(connection, name);
        List<String> names = new ArrayList<>();
        List<String> types = new ArrayList<>();
        for (Object each : columns) {
            Map<?, ?> column = (Map<?, ?>) each;
            String column_name = (String) column.get("name");
            if (!target.containsKey(column_name.toLowerCase(Locale.ROOT))) {
                throw new IllegalStateException("kolom " + name + "." + column_name + " di arsip tidak ada di database tujuan");
            }
            names.add(column_name);
            types.add((String) column.get("type"));
        }
        if (names.isEmpty()) return 0;
        StringBuilder sql = new StringBuilder("INSERT INTO ").append(dialect.quote(name)).append(" (");
        StringBuilder marks = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) {
                sql.append(", ");
                marks.append(", ");
            }
            sql.append(dialect.quote(names.get(i)));
            marks.append('?');
        }
        sql.append(") VALUES (").append(marks).append(')');
        boolean triggers = dialect.hasUserTriggers(connection, name);
        MessageDigest sha = sha256();
        long rows = 0;
        try (InputStream raw = storage.open(file);
             DigestInputStream digest = new DigestInputStream(raw, sha);
             InputStream plain = new GZIPInputStream(SegmentedGcm.decrypt(digest, key));
             MappingIterator<Map<String, Object>> iterator = json.readerFor(Map.class).readValues(plain);
             PreparedStatement insert = connection.prepareStatement(sql.toString())) {
            int pending = 0;
            while (iterator.hasNextValue()) {
                Map<String, Object> row = iterator.nextValue();
                if (pending == 0) begin(connection, name, triggers);
                for (int i = 0; i < names.size(); i++) bind(insert, i + 1, row.get(names.get(i)), types.get(i));
                insert.addBatch();
                rows++;
                if (++pending == INSERT_BATCH) {
                    flush(connection, insert, name, triggers);
                    pending = 0;
                }
            }
            if (pending > 0) flush(connection, insert, name, triggers);
            byte[] rest = new byte[8192];
            while (digest.read(rest) >= 0) {
                // ** sisa byte ikut di-hash
            }
        } catch (SQLException | IOException | RuntimeException e) {
            connection.rollback();
            throw e;
        }
        if (!hex(sha.digest()).equals(hash)) throw new IllegalStateException("hash arsip " + file + " tidak cocok dengan manifest");
        mover.prepare(connection);
        dialect.advanceSequences(connection, name);
        connection.commit();
        return rows;
    }

    /**
     * awal transaksi batch: sesi disiapkan aplikasi, trigger aplikasi dimatikan untuk transaksi ini saja. ALTER TABLE
     * menunggu kunci paling lama {@link LockRetry#LOCK} lalu dicoba lagi, sama seperti pindah DB: ALTER yang antre di
     * belakang transaksi panjang tenant lain menahan semua penulis tabel itu. Dipanggil tanpa tulisan yang belum commit.
     */
    private void begin(Connection connection, String table, boolean triggers) throws SQLException {
        if (!triggers) {
            mover.prepare(connection);
            return;
        }
        LockRetry.run("pulihkan arsip: matikan trigger tabel " + table, () -> {
            mover.prepare(connection);
            execute(connection, dialect.ddlLockTimeout(LockRetry.LOCK));
            execute(connection, Collections.singletonList(dialect.disableTriggers(table)));
            execute(connection, dialect.resetDdlLockTimeout());
        }, () -> rollbackQuietly(connection), sleeper);
    }

    private static void rollbackQuietly(Connection connection) {
        try {
            connection.rollback();
        } catch (SQLException e) {
            log.warn("rollback setelah tunggu kunci gagal: {}", e.getMessage());
        }
    }

    private void flush(Connection connection, PreparedStatement insert, String table, boolean triggers) throws SQLException {
        insert.executeBatch();
        if (triggers) execute(connection, Collections.singletonList(dialect.enableTriggers(table)));
        connection.commit();
    }

    private void bind(PreparedStatement insert, int index, Object value, String type) throws SQLException {
        if (value == null) {
            insert.setNull(index, Types.NULL);
        } else if (value instanceof Map) {
            insert.setBytes(index, Base64.getDecoder().decode((String) ((Map<?, ?>) value).get(BINARY)));
        } else if (value instanceof Boolean) {
            insert.setBoolean(index, (Boolean) value);
        } else {
            dialect.bindText(insert, index, value.toString());
        }
    }

    private void restoreFiles(String prefix, byte[] key, TenantFileStore files) throws IOException {
        String base = prefix + "/files/";
        long[] restored = {0};
        storage.list(base, path -> {
            String rest = path.substring(base.length());
            int slash = rest.indexOf('/');
            if (slash <= 0 || !rest.endsWith(".enc")) return;
            TenantFile file = new TenantFile(rest.substring(0, slash), rest.substring(slash + 1, rest.length() - 4));
            try (InputStream in = SegmentedGcm.decrypt(storage.open(path), key)) {
                files.restore(file, in);
                restored[0]++;
            } catch (Exception e) {
                throw new IllegalStateException("pulihkan file " + file + " gagal: " + e.getMessage(), e);
            }
        });
        log.info("arsip {}: {} file dipulihkan", prefix, restored[0]);
    }

    // ---------------------------------------------------------------- baris JSON

    /** menulis satu baris sebagai objek JSON; kolom dicatat dari baris pertama untuk manifest */
    private static final class RowWriter {
        private final JsonGenerator generator;
        private final List<Map<String, String>> columns;
        private String[] names;
        private int[] types;

        RowWriter(JsonGenerator generator, List<Map<String, String>> columns) {
            this.generator = generator;
            this.columns = columns;
        }

        void write(ResultSet row) throws SQLException, IOException {
            if (names == null) {
                ResultSetMetaData meta = row.getMetaData();
                names = new String[meta.getColumnCount()];
                types = new int[names.length];
                for (int i = 0; i < names.length; i++) {
                    names[i] = meta.getColumnName(i + 1);
                    types[i] = meta.getColumnType(i + 1);
                    Map<String, String> column = new TreeMap<>();
                    column.put("name", names[i]);
                    column.put("type", meta.getColumnTypeName(i + 1));
                    columns.add(column);
                }
            }
            generator.writeStartObject();
            for (int i = 0; i < names.length; i++) {
                generator.writeFieldName(names[i]);
                writeValue(row, i + 1, types[i]);
            }
            generator.writeEndObject();
        }

        private void writeValue(ResultSet row, int index, int type) throws SQLException, IOException {
            switch (type) {
                case Types.BINARY:
                case Types.VARBINARY:
                case Types.LONGVARBINARY:
                case Types.BLOB: {
                    byte[] bytes = row.getBytes(index);
                    if (bytes == null) {
                        generator.writeNull();
                    } else {
                        generator.writeStartObject();
                        generator.writeStringField(BINARY, Base64.getEncoder().encodeToString(bytes));
                        generator.writeEndObject();
                    }
                    return;
                }
                case Types.BIT:
                case Types.BOOLEAN: {
                    boolean value = row.getBoolean(index);
                    if (row.wasNull()) generator.writeNull();
                    else generator.writeBoolean(value);
                    return;
                }
                default: {
                    String value = row.getString(index);
                    if (value == null) generator.writeNull();
                    else generator.writeString(value);
                }
            }
        }
    }

    // ---------------------------------------------------------------- bantuan

    private List<String> primaryKey(Connection connection, String table) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        TreeMap<Short, String> columns = new TreeMap<>();
        for (String name : new String[]{table, table.toLowerCase(Locale.ROOT), table.toUpperCase(Locale.ROOT)}) {
            try (ResultSet keys = meta.getPrimaryKeys(connection.getCatalog(), connection.getSchema(), name)) {
                while (keys.next()) columns.put(keys.getShort("KEY_SEQ"), keys.getString("COLUMN_NAME"));
            }
            if (!columns.isEmpty()) break;
        }
        return new ArrayList<>(columns.values());
    }

    private Map<String, String> targetColumns(Connection connection, String table) throws SQLException {
        Map<String, String> columns = new LinkedHashMap<>();
        mover.prepare(connection);
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT * FROM " + dialect.quote(table) + " WHERE 1 = 0")) {
            ResultSetMetaData meta = rows.getMetaData();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                columns.put(meta.getColumnName(i).toLowerCase(Locale.ROOT), meta.getColumnTypeName(i));
            }
        }
        return columns;
    }

    /** versi Flyway database tenant (bila ada), supaya pemulihan tahu skema arsip */
    private String schemaVersion(Connection connection) {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT version FROM flyway_schema_history WHERE success = TRUE "
                     + "AND version IS NOT NULL ORDER BY installed_rank DESC LIMIT 1")) {
            String version = rows.next() ? rows.getString(1) : null;
            connection.commit();
            return version;
        } catch (SQLException e) {
            try {
                connection.rollback();
            } catch (SQLException ignored) {
                // ** tabel flyway tidak ada: versi kosong
            }
            return null;
        }
    }

    private static void execute(Connection connection, List<String> sql) throws SQLException {
        for (String each : sql) {
            try (Statement statement = connection.createStatement()) {
                statement.execute(each);
            }
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b));
        return out.toString();
    }
}
