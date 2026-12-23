package com.onevour.core.oniv.tenant.dialect;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Bagian yang memang beda antar engine. Satu implementasi per engine, disediakan library; aplikasi tidak menulis
 * dialect sendiri.
 */
public interface DatabaseDialect {

    /** nama database tenant / bersama: huruf kecil, angka, garis bawah; aman dipakai tanpa escape tambahan */
    Pattern DATABASE_NAME = Pattern.compile("^[a-z][a-z0-9_]{0,62}$");

    /** nama user dari Vault: huruf, angka, garis bawah, minus, titik */
    Pattern USER_NAME = Pattern.compile("^[A-Za-z0-9_.-]{1,128}$");

    String driverClassName();

    /** URL JDBC ke satu database di node */
    String jdbcUrl(String host, int port, String database);

    /** URL JDBC untuk perintah tingkat server (CREATE DATABASE): PostgreSQL lewat database postgres */
    String serverUrl(String host, int port);

    /**
     * {@link #jdbcUrl} dengan TLS wajib dan sertifikat server diverifikasi (CA + nama host), tanpa turun ke plaintext
     * (pindah DB {@code tls_required}, 2.6.1).
     *
     * @param caPath file PEM CA; null = CA baku driver
     */
    String verifiedJdbcUrl(String host, int port, String database, String caPath);

    /** {@link #serverUrl} dengan TLS terverifikasi seperti {@link #verifiedJdbcUrl} */
    String verifiedServerUrl(String host, int port, String caPath);

    /** setiap koneksi baru berjalan di UTC, sama dengan JVM dan hibernate.jdbc.time_zone semua aplikasi */
    String sessionInitSql();

    /** query satu parameter (nama database) yang mengembalikan baris bila database sudah ada */
    String existsQuery();

    /**
     * Perintah membuat database tenant, dijalankan berurutan dengan user provisioner di luar transaksi.
     *
     * @param database    nama database, harus lolos {@link #DATABASE_NAME}
     * @param runtimeUser user runtime aplikasi di node ini (pemilik / satu-satunya penerima akses)
     */
    List<String> createDatabase(String database, String runtimeUser);

    /** perintah menghapus database tenant (purge setelah masa tunggu) */
    String dropDatabase(String database);

    /** nama tabel / kolom yang boleh dipakai pindah DB tanpa escape tambahan */
    Pattern IDENTIFIER = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$]{0,63}$");

    /** nama tabel / kolom dengan kutip engine; nama di luar {@link #IDENTIFIER} ditolak */
    String quote(String identifier);

    /** perintah sesi koneksi tujuan sebelum salin / hapus pindah DB (mis. MariaDB mematikan cek foreign key sesi) */
    default List<String> beforeMove() {
        return java.util.Collections.emptyList();
    }

    /** kebalikan {@link #beforeMove}, dijalankan sebelum koneksi dikembalikan ke pool */
    default List<String> afterMove() {
        return java.util.Collections.emptyList();
    }

    /**
     * batas waktu satu statement di sesi koneksi ini (ekspor: query macet tidak menahan transaksi tanpa batas);
     * dijalankan saat autocommit (bukan di dalam transaksi). Kosong = engine tidak mendukung.
     */
    default List<String> statementTimeout(java.time.Duration timeout) {
        return java.util.Collections.emptyList();
    }

    /** kembalikan batas waktu statement ke nilai baku server sebelum koneksi kembali ke pool */
    default List<String> resetStatementTimeout() {
        return java.util.Collections.emptyList();
    }

    /**
     * true bila tabel punya trigger buatan aplikasi yang harus dimatikan selama baris disalin (trigger bisa mengubah /
     * menggandakan baris salinan)
     */
    default boolean hasUserTriggers(java.sql.Connection connection, String table) throws java.sql.SQLException {
        return false;
    }

    /** perintah mematikan trigger aplikasi tabel di dalam transaksi batch (hanya dipanggil bila hasUserTriggers) */
    default String disableTriggers(String table) {
        throw new UnsupportedOperationException("trigger tidak bisa dimatikan di engine ini");
    }

    default String enableTriggers(String table) {
        throw new UnsupportedOperationException("trigger tidak bisa dimatikan di engine ini");
    }

    /**
     * batas tunggu kunci untuk DDL berikutnya di transaksi ini (mis. {@link #disableTriggers}); engine tanpa DDL
     * transaksional mengembalikan kosong
     */
    default List<String> ddlLockTimeout(java.time.Duration lock) {
        return java.util.Collections.emptyList();
    }

    /** kembalikan batas tunggu kunci transaksi ini ke nilai sesi setelah DDL dari {@link #ddlLockTimeout} */
    default List<String> resetDdlLockTimeout() {
        return java.util.Collections.emptyList();
    }

    /**
     * hapus paling banyak {@code ?} (parameter terakhir) baris tabel yang cocok {@code where} (null = semua baris);
     * dipakai hapus bertahap purge / bersihkan asal pindah DB, satu transaksi pendek per batch
     */
    String deleteBatch(String quotedTable, String where);

    /** perintah batas waktu statement dan tunggu kunci untuk transaksi batch berikutnya */
    List<String> batchTimeouts(java.time.Duration statement, java.time.Duration lock);

    /** kembalikan batas waktu sesi ke nilai server sebelum koneksi kembali ke pool (engine yang memakai setelan sesi) */
    default List<String> resetBatchTimeouts() {
        return java.util.Collections.emptyList();
    }

    /** ikat nilai teks arsip ke kolom apa pun (angka, tanggal, json, uuid): engine yang mengubah ke tipe kolom */
    default void bindText(java.sql.PreparedStatement statement, int index, String value) throws java.sql.SQLException {
        statement.setString(index, value);
    }

    /** ukuran database yang sedang dipakai koneksi (data + indeks), byte */
    long databaseBytes(java.sql.Connection connection) throws java.sql.SQLException;

    /** ukuran tabel (data + indeks, byte) dan perkiraan jumlah baris dari statistik engine; null = tabel tidak ada */
    long[] tableStats(java.sql.Connection connection, String table) throws java.sql.SQLException;

    /**
     * INSERT yang menimpa baris dengan primary key sama (salin bertahap pindah DB online): baris yang disalin ulang
     * tidak gagal dan tidak ganda. Parameter {@code ?} urut {@code quotedColumns}.
     *
     * @param quotedKey kolom primary key (sudah dikutip), bagian dari {@code quotedColumns}
     */
    String upsert(String quotedTable, List<String> quotedColumns, List<String> quotedKey);

    /**
     * syarat keyset "baris sesudah primary key terakhir" untuk {@code ORDER BY quotedKey}; parameter dari
     * {@link #keysetParams}. Baku: perbandingan row value {@code (a, b) > (?, ?)}.
     */
    default String keysetAfter(List<String> quotedKey) {
        if (quotedKey.size() == 1) return quotedKey.get(0) + " > ?";
        return "(" + String.join(", ", quotedKey) + ") > (" + String.join(", ", java.util.Collections.nCopies(quotedKey.size(), "?")) + ")";
    }

    /** nilai parameter {@link #keysetAfter} dari nilai primary key terakhir (urut kolom) */
    default List<Object> keysetParams(List<Object> last) {
        return last;
    }

    /** naikkan sequence tabel sampai nilai terbesar hasil salin, supaya INSERT berikutnya tidak bentrok */
    default void advanceSequences(java.sql.Connection connection, String table) throws java.sql.SQLException {
    }

    static String requireIdentifier(String identifier) {
        if (identifier == null || !IDENTIFIER.matcher(identifier).matches()) {
            throw new IllegalArgumentException("nama tabel / kolom tidak didukung: " + identifier);
        }
        return identifier;
    }

    static String requireName(String database) {
        if (database == null || !DATABASE_NAME.matcher(database).matches()) {
            throw new IllegalArgumentException("nama database tidak valid: " + database);
        }
        return database;
    }

    static String requireUser(String user) {
        if (user == null || !USER_NAME.matcher(user).matches()) {
            throw new IllegalArgumentException("nama user database tidak valid");
        }
        return user;
    }
}
