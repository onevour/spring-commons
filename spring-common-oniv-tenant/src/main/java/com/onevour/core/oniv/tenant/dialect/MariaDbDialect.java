package com.onevour.core.oniv.tenant.dialect;

import java.util.Collections;
import java.util.List;

/** MariaDB (Salesman, CSA, DRC). */
public class MariaDbDialect implements DatabaseDialect {

    /** parameter baku semua node MariaDB; tidak disetel per aplikasi */
    /** assureReadOnly: setReadOnly(true) benar-benar menjadikan sesi read-only (tenant yang sedang pindah DB) */
    static final String PARAMS = "?useUnicode=true&characterEncoding=UTF-8&assureReadOnly=true";

    @Override
    public String driverClassName() {
        return "org.mariadb.jdbc.Driver";
    }

    @Override
    public String jdbcUrl(String host, int port, String database) {
        return "jdbc:mariadb://" + host + ":" + port + "/" + DatabaseDialect.requireName(database) + PARAMS;
    }

    @Override
    public String serverUrl(String host, int port) {
        return "jdbc:mariadb://" + host + ":" + port + "/" + PARAMS;
    }

    /**
     * Connector/J 3.x: sslMode=verify-full = TLS wajib, sertifikat dicek terhadap CA dan nama host; tanpa serverSslCert
     * = truststore JVM
     */
    static String verifiedParams(String caPath) {
        return "&sslMode=verify-full" + (caPath == null ? "" : "&serverSslCert=" + caPath);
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
        return "SET time_zone = '+00:00'";
    }

    @Override
    public String existsQuery() {
        return "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?";
    }

    /**
     * Hanya CREATE DATABASE: user runtime aplikasi sudah punya hak atas pola nama database aplikasinya
     * (GRANT ALL ON `csa\_%`.*, disiapkan sekali per node), sehingga provisioner cukup punya hak CREATE tanpa GRANT
     * OPTION.
     */
    @Override
    public List<String> createDatabase(String database, String runtimeUser) {
        String name = DatabaseDialect.requireName(database);
        DatabaseDialect.requireUser(runtimeUser);
        return Collections.singletonList(
                "CREATE DATABASE IF NOT EXISTS `" + name + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci");
    }

    @Override
    public String dropDatabase(String database) {
        return "DROP DATABASE IF EXISTS `" + DatabaseDialect.requireName(database) + "`";
    }

    @Override
    public String quote(String identifier) {
        return "`" + DatabaseDialect.requireIdentifier(identifier) + "`";
    }

    /** cek foreign key hanya untuk sesi koneksi ini; auto_increment naik sendiri mengikuti id yang disalin */
    @Override
    public List<String> beforeMove() {
        return Collections.singletonList("SET FOREIGN_KEY_CHECKS = 0");
    }

    @Override
    public List<String> afterMove() {
        return Collections.singletonList("SET FOREIGN_KEY_CHECKS = 1");
    }

    /** MariaDB: max_statement_time dalam detik (pecahan boleh) */
    @Override
    public List<String> statementTimeout(java.time.Duration timeout) {
        return Collections.singletonList("SET SESSION max_statement_time = " + Math.max(1, timeout.getSeconds()));
    }

    @Override
    public List<String> resetStatementTimeout() {
        return Collections.singletonList("SET SESSION max_statement_time = DEFAULT");
    }

    @Override
    public String deleteBatch(String quotedTable, String where) {
        String filter = where == null ? "" : " WHERE " + where;
        return "DELETE FROM " + quotedTable + filter + " LIMIT ?";
    }

    /**
     * ON DUPLICATE KEY UPDATE juga menyala untuk unique key lain (bukan hanya primary key): baris tenant yang bentrok
     * unique key dengan baris lain di tujuan ditimpa, bukan gagal. Tabel yang semua kolomnya primary key: update kosong.
     */
    @Override
    public String upsert(String quotedTable, List<String> quotedColumns, List<String> quotedKey) {
        StringBuilder set = new StringBuilder();
        for (String column : quotedColumns) {
            if (quotedKey.contains(column)) continue;
            if (set.length() > 0) set.append(", ");
            set.append(column).append(" = VALUES(").append(column).append(')');
        }
        if (set.length() == 0) set.append(quotedKey.get(0)).append(" = ").append(quotedKey.get(0));
        return "INSERT INTO " + quotedTable + " (" + String.join(", ", quotedColumns) + ") VALUES ("
                + String.join(", ", Collections.nCopies(quotedColumns.size(), "?")) + ") ON DUPLICATE KEY UPDATE " + set;
    }

    /**
     * Primary key gabungan ditulis {@code a > ? OR (a = ? AND b > ?)}, bukan row value {@code (a, b) > (?, ?)}: optimizer
     * MariaDB tidak menjamin range scan indeks untuk perbandingan row value, sedangkan bentuk OR ini dipecah menjadi
     * range biasa di indeks primary key.
     */
    @Override
    public String keysetAfter(List<String> quotedKey) {
        if (quotedKey.size() == 1) return quotedKey.get(0) + " > ?";
        StringBuilder sql = new StringBuilder("(");
        for (int i = 0; i < quotedKey.size(); i++) {
            if (i > 0) sql.append(" OR ");
            sql.append('(');
            for (int j = 0; j < i; j++) sql.append(quotedKey.get(j)).append(" = ? AND ");
            sql.append(quotedKey.get(i)).append(" > ?)");
        }
        return sql.append(')').toString();
    }

    @Override
    public List<Object> keysetParams(List<Object> last) {
        if (last.size() == 1) return last;
        List<Object> params = new java.util.ArrayList<>();
        for (int i = 0; i < last.size(); i++) params.addAll(last.subList(0, i + 1));
        return params;
    }

    // ** MariaDB tidak punya setelan per transaksi: setelan sesi, dikembalikan resetBatchTimeouts
    @Override
    public List<String> batchTimeouts(java.time.Duration statement, java.time.Duration lock) {
        return java.util.Arrays.asList("SET SESSION max_statement_time = " + statement.toMillis() / 1000.0,
                "SET SESSION innodb_lock_wait_timeout = " + Math.max(1, lock.getSeconds()));
    }

    @Override
    public List<String> resetBatchTimeouts() {
        return java.util.Arrays.asList("SET SESSION max_statement_time = DEFAULT", "SET SESSION innodb_lock_wait_timeout = DEFAULT");
    }

    @Override
    public long databaseBytes(java.sql.Connection connection) throws java.sql.SQLException {
        return PostgresDialect.single(connection, "SELECT COALESCE(SUM(data_length + index_length), 0) FROM information_schema.TABLES "
                + "WHERE table_schema = DATABASE()", null)[0];
    }

    // ** TABLE_ROWS InnoDB = perkiraan, cukup untuk ukuran
    @Override
    public long[] tableStats(java.sql.Connection connection, String table) throws java.sql.SQLException {
        return PostgresDialect.single(connection, "SELECT COALESCE(data_length + index_length, 0), COALESCE(table_rows, 0) "
                + "FROM information_schema.TABLES WHERE table_schema = DATABASE() AND table_name = ?", table);
    }
}
