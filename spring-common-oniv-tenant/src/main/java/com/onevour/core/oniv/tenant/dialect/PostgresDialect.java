package com.onevour.core.oniv.tenant.dialect;

import java.util.Arrays;
import java.util.List;

/** PostgreSQL (ERP, HR): database tenant dimiliki user runtime aplikasi, tertutup untuk PUBLIC. */
public class PostgresDialect implements DatabaseDialect {

    /** statement_timeout dalam milidetik untuk sesi ini (SET di luar transaksi supaya tidak ikut rollback) */
    @Override
    public List<String> statementTimeout(java.time.Duration timeout) {
        return java.util.Collections.singletonList("SET statement_timeout = " + Math.max(1, timeout.toMillis()));
    }

    @Override
    public List<String> resetStatementTimeout() {
        return java.util.Collections.singletonList("SET statement_timeout TO DEFAULT");
    }


    @Override
    public String driverClassName() {
        return "org.postgresql.Driver";
    }

    @Override
    public String jdbcUrl(String host, int port, String database) {
        return "jdbc:postgresql://" + host + ":" + port + "/" + DatabaseDialect.requireName(database);
    }

    @Override
    public String serverUrl(String host, int port) {
        return "jdbc:postgresql://" + host + ":" + port + "/postgres";
    }

    /** verify-full: TLS wajib, sertifikat dicek terhadap CA dan nama host; tanpa sslrootcert = ~/.postgresql/root.crt */
    static String verifiedParams(String caPath) {
        return "?sslmode=verify-full" + (caPath == null ? "" : "&sslrootcert=" + caPath);
    }

    @Override
    public String verifiedJdbcUrl(String host, int port, String database, String caPath) {
        return jdbcUrl(host, port, database) + verifiedParams(caPath);
    }

    @Override
    public String verifiedServerUrl(String host, int port, String caPath) {
        return serverUrl(host, port) + verifiedParams(caPath);
    }

    @Override
    public String sessionInitSql() {
        return "SET TIME ZONE 'UTC'";
    }

    @Override
    public String existsQuery() {
        return "SELECT 1 FROM pg_database WHERE datname = ?";
    }

    @Override
    public List<String> createDatabase(String database, String runtimeUser) {
        String name = DatabaseDialect.requireName(database);
        String owner = DatabaseDialect.requireUser(runtimeUser);
        return Arrays.asList(
                "CREATE DATABASE \"" + name + "\" OWNER \"" + owner + "\" ENCODING 'UTF8'",
                "REVOKE ALL ON DATABASE \"" + name + "\" FROM PUBLIC");
    }

    @Override
    public String dropDatabase(String database) {
        // ** WITH (FORCE), PostgreSQL 13+: koneksi pool instance lain ke database tenant diputus
        return "DROP DATABASE IF EXISTS \"" + DatabaseDialect.requireName(database) + "\" WITH (FORCE)";
    }

    private static final java.util.regex.Pattern NEXTVAL = java.util.regex.Pattern.compile("nextval\\('([^']+)'");

    @Override
    public String quote(String identifier) {
        return "\"" + DatabaseDialect.requireIdentifier(identifier) + "\"";
    }

    @Override
    public boolean hasUserTriggers(java.sql.Connection connection, String table) throws java.sql.SQLException {
        String sql = "SELECT 1 FROM pg_trigger g JOIN pg_class c ON c.oid = g.tgrelid JOIN pg_namespace n ON n.oid = c.relnamespace "
                + "WHERE NOT g.tgisinternal AND n.nspname = current_schema() AND c.relname = ?";
        try (java.sql.PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, table);
            try (java.sql.ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    /**
     * Di dalam transaksi batch: ALTER TABLE ikut transaksi PostgreSQL, jadi trigger hanya mati untuk transaksi ini dan
     * menyala lagi sebelum commit; tenant lain tidak pernah melihatnya mati. Butuh user runtime pemilik tabel.
     */
    @Override
    public String disableTriggers(String table) {
        return "ALTER TABLE " + quote(table) + " DISABLE TRIGGER USER";
    }

    @Override
    public String enableTriggers(String table) {
        return "ALTER TABLE " + quote(table) + " ENABLE TRIGGER USER";
    }

    // ** SET LOCAL: hanya transaksi ini; ALTER TABLE yang antre di belakang transaksi lain menahan semua penulis tabel
    @Override
    public List<String> ddlLockTimeout(java.time.Duration lock) {
        return java.util.Collections.singletonList("SET LOCAL lock_timeout = " + lock.toMillis());
    }

    @Override
    public List<String> resetDdlLockTimeout() {
        return java.util.Collections.singletonList("SET LOCAL lock_timeout TO DEFAULT");
    }

    @Override
    public void advanceSequences(java.sql.Connection connection, String table) throws java.sql.SQLException {
        java.util.Map<String, String> sequences = new java.util.LinkedHashMap<>();
        String sql = "SELECT column_name, coalesce(pg_get_serial_sequence(quote_ident(table_name), column_name), column_default) "
                + "FROM information_schema.columns WHERE table_schema = current_schema() AND table_name = ? "
                + "AND (column_default LIKE 'nextval(%' OR is_identity = 'YES')";
        try (java.sql.PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, table);
            try (java.sql.ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String sequence = rows.getString(2);
                    if (sequence == null) continue;
                    java.util.regex.Matcher matcher = NEXTVAL.matcher(sequence);
                    if (matcher.find()) sequences.put(rows.getString(1), matcher.group(1));
                    else if (!sequence.contains("(")) sequences.put(rows.getString(1), sequence);
                }
            }
        }
        for (java.util.Map.Entry<String, String> e : sequences.entrySet()) {
            // nama sequence dari katalog PostgreSQL, bukan dari input; nilai dibaca lewat regclass
            String advance = "SELECT setval(?::regclass, x.m) FROM (SELECT max(" + quote(e.getKey()) + ") AS m FROM " + quote(table)
                    + ") x WHERE x.m IS NOT NULL AND x.m > (SELECT last_value FROM " + e.getValue() + ")";
            try (java.sql.PreparedStatement statement = connection.prepareStatement(advance)) {
                statement.setString(1, e.getValue());
                statement.executeQuery().close();
            }
        }
    }

    // ** primary key saja yang jadi target konflik; tabel yang semua kolomnya primary key cukup DO NOTHING
    @Override
    public String upsert(String quotedTable, List<String> quotedColumns, List<String> quotedKey) {
        StringBuilder set = new StringBuilder();
        for (String column : quotedColumns) {
            if (quotedKey.contains(column)) continue;
            if (set.length() > 0) set.append(", ");
            set.append(column).append(" = EXCLUDED.").append(column);
        }
        String action = set.length() == 0 ? "DO NOTHING" : "DO UPDATE SET " + set;
        return "INSERT INTO " + quotedTable + " (" + String.join(", ", quotedColumns) + ") VALUES ("
                + String.join(", ", java.util.Collections.nCopies(quotedColumns.size(), "?")) + ") ON CONFLICT ("
                + String.join(", ", quotedKey) + ") " + action;
    }

    // ** PostgreSQL tidak punya DELETE .. LIMIT: batasi lewat ctid (tidak butuh primary key)
    @Override
    public String deleteBatch(String quotedTable, String where) {
        String filter = where == null ? "" : " WHERE " + where;
        return "DELETE FROM " + quotedTable + " WHERE ctid = ANY (ARRAY(SELECT ctid FROM " + quotedTable + filter + " LIMIT ?))";
    }

    // ** SET LOCAL: hanya untuk transaksi batch ini, hilang saat commit
    @Override
    public List<String> batchTimeouts(java.time.Duration statement, java.time.Duration lock) {
        return java.util.Arrays.asList("SET LOCAL statement_timeout = " + statement.toMillis(),
                "SET LOCAL lock_timeout = " + lock.toMillis());
    }

    // ** tanpa cast, driver mengirim varchar dan PostgreSQL menolak varchar ke kolom integer / timestamp / json
    @Override
    public void bindText(java.sql.PreparedStatement statement, int index, String value) throws java.sql.SQLException {
        statement.setObject(index, value, java.sql.Types.OTHER);
    }

    @Override
    public long databaseBytes(java.sql.Connection connection) throws java.sql.SQLException {
        return single(connection, "SELECT pg_database_size(current_database())", null)[0];
    }

    @Override
    public long[] tableStats(java.sql.Connection connection, String table) throws java.sql.SQLException {
        return single(connection, "SELECT pg_total_relation_size(c.oid), GREATEST(c.reltuples, 0)::bigint FROM pg_class c "
                + "JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = current_schema() AND c.relname = ?", table);
    }

    static long[] single(java.sql.Connection connection, String sql, String table) throws java.sql.SQLException {
        try (java.sql.PreparedStatement statement = connection.prepareStatement(sql)) {
            if (table != null) statement.setString(1, table);
            try (java.sql.ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) return null;
                int columns = rows.getMetaData().getColumnCount();
                long[] values = new long[columns];
                for (int i = 0; i < columns; i++) values[i] = rows.getLong(i + 1);
                return values;
            }
        }
    }
}
