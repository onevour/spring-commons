package com.onevour.core.oniv.tenant.move;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Bantuan untuk {@link TenantDataMover#tables}: cari tabel dari skema dan urutkan induk dulu. Sama untuk semua engine. */
public final class TenantTables {

    /**
     * tabel milik library di database utama (catatan pindah DB): bukan data tenant, tidak pernah dipindah, dan aplikasi
     * tidak perlu menyebutnya di aturan pindahnya sendiri
     */
    public static final Set<String> LIBRARY_TABLES = Set.of(JdbcMoveStore.TABLE, JdbcMoveStore.TABLES, TriggerChangeCapture.LOG,
            com.onevour.core.oniv.tenant.provisioning.FilePurgeQueue.TABLE,
            com.onevour.core.oniv.tenant.provisioning.PurgeStore.TABLE,
            com.onevour.core.oniv.tenant.provisioning.PurgeStore.TABLES,
            com.onevour.core.oniv.tenant.archive.ArchiveStore.TABLE,
            com.onevour.core.oniv.tenant.export.ExportStore.TABLE);

    /** kolom pertama syarat baris, mis. {@code company_id = ?} / {@code "company_id" IN (..)} */
    private static final java.util.regex.Pattern FILTER_COLUMN =
            java.util.regex.Pattern.compile("^\\s*[\"`]?([A-Za-z_][A-Za-z0-9_]*)[\"`]?\\s*(=|IN\\b|LIKE\\b|= ANY)", java.util.regex.Pattern.CASE_INSENSITIVE);

    private TenantTables() {
    }

    /** semua tabel dasar database [connection] beserta kolomnya (huruf kecil), urut nama, tanpa {@link #LIBRARY_TABLES} */
    public static Map<String, Set<String>> columns(Connection connection) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        Map<String, Set<String>> tables = new TreeMap<>();
        try (ResultSet rows = meta.getTables(connection.getCatalog(), connection.getSchema(), "%", new String[]{"TABLE"})) {
            while (rows.next()) {
                String name = rows.getString("TABLE_NAME");
                if (!LIBRARY_TABLES.contains(name.toLowerCase(Locale.ROOT))) tables.put(name, new HashSet<>());
            }
        }
        try (ResultSet rows = meta.getColumns(connection.getCatalog(), connection.getSchema(), "%", "%")) {
            while (rows.next()) {
                Set<String> own = tables.get(rows.getString("TABLE_NAME"));
                if (own != null) own.add(rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
            }
        }
        return tables;
    }

    /** tabel dasar yang punya semua kolom [required] (tanpa beda huruf besar / kecil), urut nama */
    public static List<String> withColumns(Connection connection, String... required) throws SQLException {
        List<String> result = new ArrayList<>();
        for (Map.Entry<String, Set<String>> table : columns(connection).entrySet()) {
            boolean all = true;
            for (String column : required) all &= table.getValue().contains(column.toLowerCase(Locale.ROOT));
            if (all) result.add(table.getKey());
        }
        return result;
    }

    /** tabel anak -> tabel induk dari foreign key di antara [tables] (rujukan ke diri sendiri diabaikan) */
    public static Map<String, Set<String>> foreignParents(Connection connection, Collection<String> tables) throws SQLException {
        DatabaseMetaData meta = connection.getMetaData();
        Map<String, Set<String>> parents = new HashMap<>();
        for (String table : tables) {
            try (ResultSet rows = meta.getImportedKeys(connection.getCatalog(), connection.getSchema(), table)) {
                while (rows.next()) {
                    String parent = rows.getString("PKTABLE_NAME");
                    if (!table.equals(parent)) parents.computeIfAbsent(table, k -> new HashSet<>()).add(parent);
                }
            }
        }
        return parents;
    }

    /**
     * Urutan salin: induk lebih dulu dari anak; urutan hapus = kebalikannya. Induk di luar [tables] (katalog global)
     * diabaikan. Foreign key melingkar = gagal, karena tidak bisa disalin berurutan.
     */
    public static List<String> order(Collection<String> tables, Map<String, Set<String>> parents) {
        Set<String> pending = new TreeSet<>(tables);
        Map<String, Set<String>> own = new HashMap<>();
        for (String table : pending) {
            Set<String> set = new HashSet<>(parents.getOrDefault(table, new HashSet<>()));
            set.retainAll(pending);
            set.remove(table);
            own.put(table, set);
        }
        List<String> ordered = new ArrayList<>();
        while (!pending.isEmpty()) {
            List<String> ready = new ArrayList<>();
            for (String table : pending) {
                if (ordered.containsAll(own.get(table))) ready.add(table);
            }
            if (ready.isEmpty()) throw new IllegalStateException("foreign key melingkar di antara tabel " + pending);
            ordered.addAll(ready);
            pending.removeAll(ready);
        }
        return ordered;
    }

    /**
     * tabel tenant yang syarat barisnya tidak didukung indeks: hapus bertahap / arsip / pindah DB memindai seluruh tabel
     * per batch bila kolom pertama syarat ({@code company_id = ?}) bukan kolom pertama indeks atau primary key. Dipakai
     * test aplikasi dan log saat start; kosong = semua aman.
     *
     * @return satu pesan per tabel bermasalah
     */
    public static List<String> missingTenantIndex(Connection connection, Collection<TenantTable> tables) throws SQLException {
        List<String> problems = new ArrayList<>();
        DatabaseMetaData meta = connection.getMetaData();
        for (TenantTable table : tables) {
            if (table.getWhere() == null) continue;
            java.util.regex.Matcher matcher = FILTER_COLUMN.matcher(table.getWhere());
            if (!matcher.find()) {
                problems.add(table.getName() + ": syarat baris '" + table.getWhere() + "' tidak diawali kolom tenant (subquery?), "
                        + "tidak bisa dicek; beri kolom tenant langsung");
                continue;
            }
            String column = matcher.group(1).toLowerCase(Locale.ROOT);
            if (!leadingColumns(meta, connection, table.getName()).contains(column)) {
                problems.add(table.getName() + ": tidak ada indeks yang diawali kolom " + column);
            }
        }
        return problems;
    }

    /** kolom pertama setiap indeks dan primary key tabel (huruf kecil) */
    private static Set<String> leadingColumns(DatabaseMetaData meta, Connection connection, String table) throws SQLException {
        Set<String> leading = new HashSet<>();
        for (String name : new String[]{table, table.toLowerCase(Locale.ROOT), table.toUpperCase(Locale.ROOT)}) {
            try (ResultSet rows = meta.getIndexInfo(connection.getCatalog(), connection.getSchema(), name, false, true)) {
                while (rows.next()) {
                    String column = rows.getString("COLUMN_NAME");
                    if (column != null && rows.getShort("ORDINAL_POSITION") == 1) leading.add(column.toLowerCase(Locale.ROOT));
                }
            }
            try (ResultSet rows = meta.getPrimaryKeys(connection.getCatalog(), connection.getSchema(), name)) {
                while (rows.next()) {
                    if (rows.getShort("KEY_SEQ") == 1) leading.add(rows.getString("COLUMN_NAME").toLowerCase(Locale.ROOT));
                }
            }
            if (!leading.isEmpty()) break;
        }
        return leading;
    }
}
