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
    public static final Set<String> LIBRARY_TABLES = Set.of(JdbcMoveStore.TABLE);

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
}
