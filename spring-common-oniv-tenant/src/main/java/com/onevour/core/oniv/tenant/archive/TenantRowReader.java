package com.onevour.core.oniv.tenant.archive;

import com.onevour.core.oniv.tenant.dialect.DatabaseDialect;
import com.onevour.core.oniv.tenant.move.TenantCursor;
import com.onevour.core.oniv.tenant.move.TenantDataMover;
import com.onevour.core.oniv.tenant.move.TenantTable;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;

/**
 * Pembaca baris satu tabel tenant untuk arsip dan ekspor: per chunk {@value #CHUNK} baris urut primary key, satu
 * transaksi pendek per chunk (tidak menahan vacuum / undo); tabel tanpa primary key dibaca dengan satu cursor.
 * Koneksi harus autocommit = false. Syarat baris tenant dari {@link TenantDataMover#tables}.
 */
public final class TenantRowReader {

    public static final int CHUNK = 10_000;

    private final DatabaseDialect dialect;

    private final TenantDataMover mover;

    /** dipanggil setelah tiap chunk (dan setelah query metadata): commit, atau biarkan transaksi snapshot pemanggil */
    private final ChunkEnd chunkEnd;

    /** akhir satu chunk baca */
    @FunctionalInterface
    public interface ChunkEnd {
        void end(Connection connection) throws SQLException;
    }

    public TenantRowReader(DatabaseDialect dialect, TenantDataMover mover) {
        this(dialect, mover, true);
    }

    /** commitEachChunk false = semua chunk dalam transaksi pemanggil (snapshot); pemanggil yang commit */
    public TenantRowReader(DatabaseDialect dialect, TenantDataMover mover, boolean commitEachChunk) {
        this(dialect, mover, commitEachChunk ? Connection::commit : connection -> {
        });
    }

    public TenantRowReader(DatabaseDialect dialect, TenantDataMover mover, ChunkEnd chunkEnd) {
        this.dialect = dialect;
        this.mover = mover;
        this.chunkEnd = chunkEnd;
    }

    private void commit(Connection connection) throws SQLException {
        chunkEnd.end(connection);
    }

    /** semua baris tenant di tabel; heartbeat tiap chunk. Hasil = jumlah baris dibaca */
    public long read(Connection connection, TenantTable table, TenantCursor.RowHandler rows, Runnable heartbeat) throws SQLException {
        mover.prepare(connection);
        List<String> pk = primaryKey(connection, table.getName());
        commit(connection);
        return pk.isEmpty() ? scan(connection, table, rows, heartbeat) : keyset(connection, table, pk, rows, heartbeat);
    }

    public long count(Connection connection, TenantTable table) throws SQLException {
        long[] rows = {0};
        TenantCursor.forEach(connection, "SELECT COUNT(*) FROM " + dialect.quote(table.getName()) + where(table, null),
                table.getParams(), row -> rows[0] = row.getLong(1));
        return rows[0];
    }

    /**
     * tabel tanpa primary key: satu cursor (tidak bisa dipotong keyset); heartbeat tetap tiap {@value #CHUNK} baris
     * supaya pelari lain tidak menganggap ekspor / arsip ini mati di tabel besar.
     */
    private long scan(Connection connection, TenantTable table, TenantCursor.RowHandler rows, Runnable heartbeat) throws SQLException {
        mover.prepare(connection);
        String sql = "SELECT * FROM " + dialect.quote(table.getName()) + where(table, null);
        long[] seen = {0};
        long count = TenantCursor.forEach(connection, sql, table.getParams(), row -> {
            rows.row(row);
            if (++seen[0] % CHUNK == 0) heartbeat.run();
        });
        commit(connection);
        return count;
    }

    private long keyset(Connection connection, TenantTable table, List<String> pk, TenantCursor.RowHandler rows, Runnable heartbeat)
            throws SQLException {
        StringBuilder order = new StringBuilder();
        StringBuilder marks = new StringBuilder();
        for (String column : pk) {
            if (order.length() > 0) {
                order.append(", ");
                marks.append(", ");
            }
            order.append(dialect.quote(column));
            marks.append('?');
        }
        String after = "(" + order + ") > (" + marks + ")";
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
                rows.row(row);
                Object[] values = new Object[pk.size()];
                for (int i = 0; i < pk.size(); i++) values[i] = row.getObject(pk.get(i));
                tail[0] = values;
            });
            commit(connection);
            total += chunk;
            heartbeat.run();
            if (chunk < CHUNK) return total;
            last = tail[0];
        }
    }

    static String where(TenantTable table, String extra) {
        String filter = table.getWhere();
        if (filter == null && extra == null) return "";
        if (filter == null) return " WHERE " + extra;
        if (extra == null) return " WHERE " + filter;
        return " WHERE (" + filter + ") AND " + extra;
    }

    static List<String> primaryKey(Connection connection, String table) throws SQLException {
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
}
