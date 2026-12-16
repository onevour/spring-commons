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
