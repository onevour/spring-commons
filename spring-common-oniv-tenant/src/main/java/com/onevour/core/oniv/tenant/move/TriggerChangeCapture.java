package com.onevour.core.oniv.tenant.move;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.dialect.DatabaseDialect;
import com.onevour.core.oniv.tenant.dialect.PostgresDialect;
import lombok.extern.slf4j.Slf4j;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Penangkap perubahan pindah DB online lewat trigger, PostgreSQL dan MariaDB (satu cara untuk semua aplikasi, tanpa
 * {@code wal_level = logical}, tanpa restart server):
 * <ul>
 * <li>tabel log {@value #LOG} di database asal: id urut, tenant key, tabel, primary key (JSON array), jenis;</li>
 * <li>trigger AFTER INSERT / UPDATE / DELETE per baris di setiap tabel tenant yang dikejar. Trigger hanya mencatat
 * baris tenant yang pindah (kolom tenant NEW atau OLD = tenant itu; UPDATE dicek keduanya), baris tenant lain tidak
 * menulis apa pun ke log;</li>
 * <li>dipasang dan dilepas per tabel dalam transaksi pendek dengan batas tunggu kunci pendek ({@link LockRetry#LOCK}),
 * dicoba {@link LockRetry#ATTEMPTS} kali dengan jeda makin panjang, lalu gagal bersih: penulis tabel yang sedang dipakai
 * transaksi panjang tidak tertahan lama di belakang DDL;</li>
 * <li>{@link #drain}: log dibaca per batch urut id, baris dibaca ulang dari asal ({@link TenantRows#recopy}), lalu id
 * yang sudah diproses dihapus dari log (id satu per satu, bukan rentang: transaksi yang commit belakangan tidak
 * hilang);</li>
 * <li>{@link #stop}: trigger tenant itu dan lognya dibuang; tabel log dan fungsi trigger ikut dibuang bila tidak ada
 * pindah lain di database itu. Aman diulang.</li>
 * </ul>
 * Tabel yang syarat tenantnya bukan kolom langsung ({@code kolom = ?}, {@code kolom IN (?)}, {@code kolom = ANY(?)}
 * di awal, tanpa OR; mis. subquery) tidak diberi trigger: {@link #captures} false, disalin utuh saat cutover.
 */
@Slf4j
public class TriggerChangeCapture extends ChangeCapture.Draining {

    /** tabel log perubahan di database asal; milik library, bukan data tenant */
    public static final String LOG = "oniv_tenant_move_change";

    /** fungsi trigger PostgreSQL (satu untuk semua tabel, argumen per trigger) */
    static final String FUNCTION = "oniv_tenant_move_log";

    /** awalan nama trigger; diikuti hash tenant key */
    static final String PREFIX = "oniv_mv_";

    /** kolom tenant di awal syarat baris: {@code company_id = ?}, {@code "company_id" IN (?)}, {@code company_id = ANY(?)} */
    private static final Pattern FILTER = Pattern.compile(
            "^\\s*[\"`]?([A-Za-z_][A-Za-z0-9_]*)[\"`]?\\s*(?:=\\s*\\?|IN\\s*\\(\\s*\\?\\s*\\)|=\\s*ANY\\s*\\(\\s*\\?\\s*\\))",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern OR = Pattern.compile("\\bOR\\b", Pattern.CASE_INSENSITIVE);

    private static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.USE_LONG_FOR_INTS);

    /** jeda antar percobaan pasang trigger; diganti di test */
    public interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    private final DatabaseDialect dialect;
    private final boolean postgres;
    private final LockRetry.Sleeper sleeper;

    public TriggerChangeCapture(DatabaseDialect dialect) {
        this(dialect, duration -> Thread.sleep(duration.toMillis()));
    }

    public TriggerChangeCapture(DatabaseDialect dialect, Sleeper sleeper) {
        this.dialect = dialect;
        this.postgres = dialect instanceof PostgresDialect;
        this.sleeper = sleeper::sleep;
    }

    /** kolom tenant dan nilainya; kolom null = semua baris tabel */
    static final class Filter {
        final String column;
        final List<Object> values;

        Filter(String column, List<Object> values) {
            this.column = column;
            this.values = values;
        }
    }

    /** syarat baris yang bisa diperiksa trigger; null = tidak bisa (subquery, OR, tanpa parameter) */
    static Filter filter(TenantTable table) {
        if (table.getWhere() == null) return new Filter(null, Collections.emptyList());
        String where = table.getWhere();
        if (OR.matcher(where).find() || table.getParams().isEmpty()) return null;
        Matcher matcher = FILTER.matcher(where);
        if (!matcher.find()) return null;
        Object first = table.getParams().get(0);
        List<Object> values = new ArrayList<>();
        if (first instanceof Collection) values.addAll((Collection<?>) first);
        else values.add(first);
        if (values.isEmpty() || values.contains(null)) return null;
        // ** syarat sisanya (AND ...) diabaikan: trigger mencatat lebih banyak, recopy memakai syarat lengkap
        return new Filter(DatabaseDialect.requireIdentifier(matcher.group(1)), values);
    }

    @Override
    public boolean captures(TenantTable table) {
        return filter(table) != null;
    }

    @Override
    public Set<String> start(DataSource source, DataSource target, RoutedTenant tenant, List<TenantTable> tables) {
        String name = triggerName(tenant.getTenantKey());
        Set<String> installed = new LinkedHashSet<>();
        try (Connection connection = source.getConnection()) {
            ensureLog(connection);
            ddlSession(connection, true);
            for (TenantTable table : tables) {
                Filter filter = filter(table);
                if (filter == null) continue;
                List<String> key = TenantRows.primaryKey(connection, table.getName());
                if (key.isEmpty()) continue;
                if (installed(connection, table.getName(), name)) continue;
                install(connection, table.getName(), name, tenant.getTenantKey(), filter, key);
                installed.add(table.getName());
            }
            ddlSession(connection, false);
        } catch (SQLException e) {
            throw new IllegalStateException("trigger pindah DB tenant " + tenant.getTenantKey() + " gagal dipasang: " + e.getMessage(), e);
        }
        if (!installed.isEmpty()) log.info("trigger pindah DB tenant {} dipasang di {} tabel", tenant.getTenantKey(), installed.size());
        return installed;
    }

    @Override
    protected List<Change> drain(DataSource source, RoutedTenant tenant, int maxRows) {
        List<Change> changes = new ArrayList<>();
        try (Connection connection = source.getConnection();
             PreparedStatement select = connection.prepareStatement("SELECT id, table_name, pk, op FROM " + LOG
                     + " WHERE tenant_key = ? ORDER BY id LIMIT ?")) {
            if (!logExists(connection)) return changes;
            select.setString(1, tenant.getTenantKey());
            select.setInt(2, maxRows);
            try (ResultSet rows = select.executeQuery()) {
                while (rows.next()) {
                    changes.add(new Change(rows.getLong(1), rows.getString(2), parse(rows.getString(3)), op(rows.getString(4))));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("log perubahan tenant " + tenant.getTenantKey() + " gagal dibaca: " + e.getMessage(), e);
        }
        return changes;
    }

    @Override
    protected void release(DataSource source, RoutedTenant tenant, List<Change> changes) {
        try (Connection connection = source.getConnection()) {
            // ** tanpa gap lock: hapus log tidak pernah menahan trigger yang sedang menulis
            int isolation = connection.getTransactionIsolation();
            connection.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            try {
                releaseBatches(connection, changes);
            } finally {
                connection.setTransactionIsolation(isolation);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("log perubahan tenant " + tenant.getTenantKey() + " gagal dibersihkan: " + e.getMessage(), e);
        }
    }

    private void releaseBatches(Connection connection, List<Change> changes) throws SQLException {
        {
            for (int i = 0; i < changes.size(); i += TenantRows.RECOPY_BATCH) {
                List<Change> batch = changes.subList(i, Math.min(changes.size(), i + TenantRows.RECOPY_BATCH));
                String sql = "DELETE FROM " + LOG + " WHERE id IN (" + String.join(", ", Collections.nCopies(batch.size(), "?")) + ")";
                try (PreparedStatement delete = connection.prepareStatement(sql)) {
                    for (int j = 0; j < batch.size(); j++) delete.setLong(j + 1, batch.get(j).getId());
                    delete.executeUpdate();
                }
            }
        }
    }

    @Override
    public long pending(DataSource source, DataSource target, RoutedTenant tenant) {
        try (Connection connection = source.getConnection()) {
            if (!logExists(connection)) return 0;
            try (PreparedStatement count = connection.prepareStatement("SELECT COUNT(*) FROM " + LOG + " WHERE tenant_key = ?")) {
                count.setString(1, tenant.getTenantKey());
                try (ResultSet rows = count.executeQuery()) {
                    rows.next();
                    return rows.getLong(1);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("log perubahan tenant " + tenant.getTenantKey() + " gagal dihitung: " + e.getMessage(), e);
        }
    }

    @Override
    public void stop(DataSource source, DataSource target, RoutedTenant tenant) {
        String name = triggerName(tenant.getTenantKey());
        try (Connection connection = source.getConnection()) {
            ddlSession(connection, true);
            List<String[]> triggers = triggers(connection, name);
            Map<String, List<String>> byTable = new LinkedHashMap<>();
            for (String[] trigger : triggers) {
                byTable.computeIfAbsent(trigger[0], table -> new ArrayList<>()).add(postgres
                        ? "DROP TRIGGER IF EXISTS " + DatabaseDialect.requireIdentifier(trigger[1]) + " ON " + dialect.quote(trigger[0])
                        : "DROP TRIGGER IF EXISTS " + dialect.quote(trigger[1]));
            }
            for (Map.Entry<String, List<String>> table : byTable.entrySet()) {
                ddl(connection, "lepas trigger pindah DB tabel " + table.getKey(), table.getValue());
            }
            if (logExists(connection)) {
                try (PreparedStatement delete = connection.prepareStatement("DELETE FROM " + LOG + " WHERE tenant_key = ?")) {
                    delete.setString(1, tenant.getTenantKey());
                    delete.executeUpdate();
                }
                // ** pindah lain di database yang sama masih memakai log dan fungsi
                if (triggers(connection, PREFIX).isEmpty()) {
                    List<String> drop = new ArrayList<>();
                    drop.add("DROP TABLE IF EXISTS " + LOG);
                    if (postgres) drop.add("DROP FUNCTION IF EXISTS " + FUNCTION + "()");
                    ddl(connection, "hapus log pindah DB", drop);
                }
            }
            ddlSession(connection, false);
            if (!triggers.isEmpty()) log.info("trigger pindah DB tenant {} dilepas ({} trigger)", tenant.getTenantKey(), triggers.size());
        } catch (SQLException e) {
            throw new IllegalStateException("trigger pindah DB tenant " + tenant.getTenantKey() + " gagal dilepas: " + e.getMessage(), e);
        }
    }

    /** jumlah trigger pindah DB tenant ini yang masih terpasang (test, pemantauan) */
    public int installedTriggers(DataSource source, String tenantKey) {
        try (Connection connection = source.getConnection()) {
            return triggers(connection, triggerName(tenantKey)).size();
        } catch (SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------- DDL per engine

    private void ensureLog(Connection connection) throws SQLException {
        if (postgres) {
            ddl(connection, "siapkan log pindah DB", Arrays.asList(
                    "CREATE TABLE IF NOT EXISTS " + LOG + " (id BIGSERIAL PRIMARY KEY, tenant_key VARCHAR(128) NOT NULL, "
                            + "table_name VARCHAR(64) NOT NULL, pk TEXT NOT NULL, op CHAR(1) NOT NULL, "
                            + "created TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP)",
                    "CREATE INDEX IF NOT EXISTS ix_" + LOG + " ON " + LOG + " (tenant_key, id)",
                    postgresFunction(schema(connection))));
        } else {
            ddl(connection, "siapkan log pindah DB", Collections.singletonList(
                    "CREATE TABLE IF NOT EXISTS " + LOG + " (id BIGINT AUTO_INCREMENT PRIMARY KEY, "
                            + "tenant_key VARCHAR(128) NOT NULL, table_name VARCHAR(64) NOT NULL, pk VARCHAR(4000) NOT NULL, "
                            + "op CHAR(1) NOT NULL, created TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, KEY ix_" + LOG + " (tenant_key, id))"));
        }
    }

    /**
     * satu fungsi untuk semua tabel: TG_ARGV = tenant key, kolom tenant ('' = semua baris), nilai tenant (JSON array
     * teks), kolom primary key (JSON array). Baris dibaca lewat to_jsonb, jadi nama kolom tidak ditulis di fungsi.
     */
    static String postgresFunction(String schema) {
        String log = "\"" + schema + "\"." + LOG;
        String match = "COALESCE(TG_ARGV[1] = '' OR (%1$s ->> TG_ARGV[1]) IN (SELECT jsonb_array_elements_text(TG_ARGV[2]::jsonb)), false)";
        String key = "(SELECT jsonb_agg(%1$s -> pk_col.name ORDER BY pk_col.pos)::text "
                + "FROM jsonb_array_elements_text(TG_ARGV[3]::jsonb) WITH ORDINALITY AS pk_col(name, pos))";
        return "CREATE OR REPLACE FUNCTION \"" + schema + "\"." + FUNCTION + "() RETURNS trigger LANGUAGE plpgsql AS $oniv$\n"
                + "DECLARE oniv_new jsonb; oniv_old jsonb; oniv_new_key text; oniv_old_key text; "
                + "oniv_new_match boolean := false; oniv_old_match boolean := false;\n"
                + "BEGIN\n"
                + "  IF TG_OP <> 'DELETE' THEN\n"
                + "    oniv_new := to_jsonb(NEW);\n"
                + "    oniv_new_match := " + String.format(match, "oniv_new") + ";\n"
                + "    IF oniv_new_match THEN\n"
                + "      oniv_new_key := " + String.format(key, "oniv_new") + ";\n"
                + "      INSERT INTO " + log + " (tenant_key, table_name, pk, op) VALUES (TG_ARGV[0], TG_TABLE_NAME, oniv_new_key, left(TG_OP, 1));\n"
                + "    END IF;\n"
                + "  END IF;\n"
                + "  IF TG_OP <> 'INSERT' THEN\n"
                + "    oniv_old := to_jsonb(OLD);\n"
                + "    oniv_old_match := " + String.format(match, "oniv_old") + ";\n"
                + "    IF oniv_old_match THEN\n"
                + "      oniv_old_key := " + String.format(key, "oniv_old") + ";\n"
                + "      IF NOT oniv_new_match OR oniv_old_key IS DISTINCT FROM oniv_new_key THEN\n"
                + "        INSERT INTO " + log + " (tenant_key, table_name, pk, op) VALUES (TG_ARGV[0], TG_TABLE_NAME, oniv_old_key, left(TG_OP, 1));\n"
                + "      END IF;\n"
                + "    END IF;\n"
                + "  END IF;\n"
                + "  RETURN NULL;\n"
                + "END\n"
                + "$oniv$";
    }

    /**
     * perintah membuat trigger satu tabel, tiga per tabel (INSERT / UPDATE / DELETE). Baris tenant lain tidak menulis
     * apa pun: PostgreSQL lewat WHEN (fungsi tidak dipanggil), MariaDB lewat IF sebelum INSERT .. VALUES (bukan
     * INSERT .. SELECT, yang memegang kunci AUTO-INC tabel log untuk setiap baris semua tenant).
     */
    List<String> createTriggers(String schema, String table, String name, String tenantKey, Filter filter, List<String> key) {
        List<String> sql = new ArrayList<>();
        String quoted = dialect.quote(table);
        String base = name + "_" + hash(table);
        if (postgres) {
            List<String> values = new ArrayList<>();
            for (Object value : filter.values) values.add(String.valueOf(value));
            String call = " FOR EACH ROW %s EXECUTE PROCEDURE \"" + schema + "\"." + FUNCTION + "(" + literal(tenantKey) + ", "
                    + literal(filter.column == null ? "" : filter.column) + ", " + literal(json(values)) + ", "
                    + literal(json(new ArrayList<Object>(key))) + ")";
            sql.add("CREATE TRIGGER " + base + "_i AFTER INSERT ON " + quoted + String.format(call, postgresWhen(filter, "NEW")));
            sql.add("CREATE TRIGGER " + base + "_u AFTER UPDATE ON " + quoted + String.format(call, postgresWhen(filter, "NEW", "OLD")));
            sql.add("CREATE TRIGGER " + base + "_d AFTER DELETE ON " + quoted + String.format(call, postgresWhen(filter, "OLD")));
            return sql;
        }
        String newMatch = mariaMatch("NEW", filter);
        String oldMatch = mariaMatch("OLD", filter);
        sql.add("CREATE TRIGGER " + dialect.quote(base + "_i") + " AFTER INSERT ON " + quoted + " FOR EACH ROW BEGIN IF " + newMatch
                + " THEN " + mariaInsert(tenantKey, table, jsonArray("NEW", key), "I") + "; END IF; END");
        sql.add("CREATE TRIGGER " + dialect.quote(base + "_u") + " AFTER UPDATE ON " + quoted + " FOR EACH ROW BEGIN IF " + newMatch
                + " THEN " + mariaInsert(tenantKey, table, jsonArray("NEW", key), "U") + "; END IF; IF " + oldMatch + " AND (NOT "
                + newMatch + " OR " + jsonArray("OLD", key) + " <> " + jsonArray("NEW", key) + ") THEN "
                + mariaInsert(tenantKey, table, jsonArray("OLD", key), "U") + "; END IF; END");
        sql.add("CREATE TRIGGER " + dialect.quote(base + "_d") + " AFTER DELETE ON " + quoted + " FOR EACH ROW BEGIN IF " + oldMatch
                + " THEN " + mariaInsert(tenantKey, table, jsonArray("OLD", key), "D") + "; END IF; END");
        return sql;
    }

    private String mariaInsert(String tenantKey, String table, String pk, String op) {
        return "INSERT INTO " + LOG + " (tenant_key, table_name, pk, op) VALUES (" + literal(tenantKey) + ", " + literal(table) + ", "
                + pk + ", '" + op + "')";
    }

    /** WHEN trigger PostgreSQL: nilai dikutip, PostgreSQL mengubah ke tipe kolom */
    private String postgresWhen(Filter filter, String... rows) {
        if (filter.column == null) return "";
        List<String> values = new ArrayList<>();
        for (Object value : filter.values) values.add(literal(String.valueOf(value)));
        List<String> checks = new ArrayList<>();
        for (String row : rows) checks.add(row + "." + dialect.quote(filter.column) + " IN (" + String.join(", ", values) + ")");
        return "WHEN (" + String.join(" OR ", checks) + ")";
    }

    private void install(Connection connection, String table, String name, String tenantKey, Filter filter, List<String> key)
            throws SQLException {
        List<String> sql = createTriggers(postgres ? schema(connection) : null, table, name, tenantKey, filter, key);
        ddl(connection, "pasang trigger pindah DB tabel " + table, () -> {
            if (partial(connection, table, name)) dropPartial(connection, table, name + "_" + hash(table));
            for (String each : sql) execute(connection, each);
        });
    }

    private void ddl(Connection connection, String what, List<String> sql) throws SQLException {
        ddl(connection, what, () -> {
            for (String each : sql) execute(connection, each);
        });
    }

    /**
     * DDL satu tabel dalam transaksi pendek (PostgreSQL: DDL transaksional, kunci dilepas saat commit) dengan batas
     * tunggu kunci {@link LockRetry#LOCK}; menunggu lebih lama = rollback, jeda makin panjang, coba lagi. MariaDB: DDL
     * commit sendiri, batas tunggu metadata lock lewat lock_wait_timeout sesi, dikembalikan setelahnya.
     */
    private void ddl(Connection connection, String what, LockRetry.Attempt statements) throws SQLException {
        boolean auto = connection.getAutoCommit();
        try {
            if (!postgres) execute(connection, "SET SESSION lock_wait_timeout = " + LockRetry.LOCK.getSeconds());
            LockRetry.run(what, () -> {
                connection.setAutoCommit(false);
                if (postgres) execute(connection, "SET LOCAL lock_timeout = " + LockRetry.LOCK.toMillis());
                statements.run();
                connection.commit();
            }, () -> rollback(connection), sleeper);
        } finally {
            if (!postgres) execute(connection, "SET SESSION lock_wait_timeout = DEFAULT");
            connection.setAutoCommit(auto);
        }
    }

    /** sisa trigger yang terpasang sebagian (pasang terputus): dibuang dulu supaya CREATE tidak bentrok */
    private void dropPartial(Connection connection, String table, String base) throws SQLException {
        for (String suffix : new String[]{"_i", "_u", "_d"}) {
            execute(connection, postgres ? "DROP TRIGGER IF EXISTS " + base + suffix + " ON " + dialect.quote(table)
                    : "DROP TRIGGER IF EXISTS " + dialect.quote(base + suffix));
        }
    }

    /**
     * MariaDB: DDL trigger dengan cek foreign key sesi mati tidak ikut mengunci tabel induk / anak foreign key. Tanpa
     * itu, transaksi aplikasi yang memegang tabel induk lalu menulis tabel anak bisa deadlock metadata lock dengan
     * CREATE / DROP TRIGGER di tabel anak, dan MariaDB selalu mengorbankan transaksi aplikasi.
     */
    private void ddlSession(Connection connection, boolean begin) throws SQLException {
        if (postgres) return;
        execute(connection, begin ? "SET SESSION foreign_key_checks = 0" : "SET SESSION foreign_key_checks = 1");
    }

    private boolean partial(Connection connection, String table, String name) throws SQLException {
        for (String[] trigger : triggers(connection, name)) {
            if (trigger[0].equalsIgnoreCase(table)) return true;
        }
        return false;
    }

    /** trigger lengkap sudah terpasang di tabel (MariaDB: ketiganya) */
    private boolean installed(Connection connection, String table, String name) throws SQLException {
        int found = 0;
        for (String[] trigger : triggers(connection, name)) {
            if (trigger[0].equalsIgnoreCase(table)) found++;
        }
        return found >= 3;
    }

    /** trigger pindah DB berawalan {@code prefix}: {tabel, nama trigger} */
    private List<String[]> triggers(Connection connection, String prefix) throws SQLException {
        String like = prefix.replace("_", "\\_") + "%";
        String sql = postgres
                ? "SELECT c.relname, g.tgname FROM pg_trigger g JOIN pg_class c ON c.oid = g.tgrelid JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE NOT g.tgisinternal AND n.nspname = current_schema() AND g.tgname LIKE ?"
                : "SELECT EVENT_OBJECT_TABLE, TRIGGER_NAME FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA = DATABASE() "
                + "AND TRIGGER_NAME LIKE ?";
        List<String[]> found = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, like);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) found.add(new String[]{rows.getString(1), rows.getString(2)});
            }
        }
        return found;
    }

    private boolean logExists(Connection connection) throws SQLException {
        String sql = postgres ? "SELECT 1 FROM information_schema.tables WHERE table_schema = current_schema() AND table_name = ?"
                : "SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, LOG);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private static String schema(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery("SELECT current_schema()")) {
            rows.next();
            return DatabaseDialect.requireIdentifier(rows.getString(1));
        }
    }

    private String mariaMatch(String row, Filter filter) {
        if (filter.column == null) return "1";
        List<String> values = new ArrayList<>();
        for (Object value : filter.values) values.add(literal(value));
        return "COALESCE(" + row + "." + dialect.quote(filter.column) + " IN (" + String.join(", ", values) + "), 0)";
    }

    private String jsonArray(String row, List<String> key) {
        List<String> columns = new ArrayList<>();
        for (String column : key) columns.add(row + "." + dialect.quote(column));
        return "JSON_ARRAY(" + String.join(", ", columns) + ")";
    }

    /** literal SQL; angka apa adanya, teks dikutip (MariaDB: backslash juga di-escape) */
    String literal(Object value) {
        if (value instanceof Number) {
            String text = value.toString();
            if (!text.matches("-?[0-9]+(\\.[0-9]+)?")) throw new IllegalArgumentException("nilai tenant tidak didukung: " + text);
            return text;
        }
        String text = String.valueOf(value);
        if (!postgres) text = text.replace("\\", "\\\\");
        return "'" + text.replace("'", "''") + "'";
    }

    /** nama trigger tenant: awalan + 8 hex SHA-256 tenant key (huruf kecil, aman untuk semua engine) */
    static String triggerName(String tenantKey) {
        return PREFIX + hash(tenantKey);
    }

    static String hash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 4; i++) hex.append(String.format(Locale.ROOT, "%02x", digest[i]));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String json(List<?> values) {
        try {
            return JSON.writeValueAsString(values);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    static List<Object> parse(String pk) {
        try {
            return new ArrayList<>(JSON.readValue(pk, List.class));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("primary key log perubahan tidak valid: " + pk, e);
        }
    }

    private static Op op(String code) {
        if ("I".equals(code)) return Op.INSERT;
        if ("D".equals(code)) return Op.DELETE;
        return Op.UPDATE;
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static void rollback(Connection connection) {
        try {
            if (!connection.getAutoCommit()) connection.rollback();
        } catch (SQLException ignored) {
            // ** error asli lebih penting
        }
    }
}
