package com.onevour.core.oniv.tenant.export;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Tabel dan kolom rahasia yang tidak boleh ikut ekspor pelanggan (hash kata sandi, token, sesi, kunci API, rahasia
 * MFA). Diberikan aplikasi lewat {@code TenantSeeder.exportExcluded()}; nama tidak peka huruf besar / kecil.
 */
public final class ExportExclusions {

    private final Set<String> tables = new HashSet<>();

    private final Map<String, Set<String>> columns = new HashMap<>();

    private ExportExclusions() {
    }

    /** tidak ada yang dikecualikan (aplikasi tanpa data rahasia) */
    public static ExportExclusions none() {
        return new ExportExclusions();
    }

    /** tabel ini tidak diekspor sama sekali */
    public ExportExclusions table(String... names) {
        for (String name : names) tables.add(norm(name));
        return this;
    }

    /** kolom tabel ini dihilangkan dari CSV */
    public ExportExclusions columns(String table, String... names) {
        Set<String> set = columns.computeIfAbsent(norm(table), t -> new HashSet<>());
        for (String name : names) set.add(norm(name));
        return this;
    }

    public boolean excludesTable(String table) {
        return tables.contains(norm(table));
    }

    public boolean excludesColumn(String table, String column) {
        return columns.getOrDefault(norm(table), Collections.emptySet()).contains(norm(column));
    }

    public Set<String> getTables() {
        return Collections.unmodifiableSet(tables);
    }

    public Map<String, Set<String>> getColumns() {
        return Collections.unmodifiableMap(columns);
    }

    private static String norm(String name) {
        return name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
    }
}
