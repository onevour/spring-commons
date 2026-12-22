package com.onevour.core.oniv.tenant;

import java.util.regex.Pattern;

/**
 * TLS terverifikasi untuk koneksi pindah DB yang wajib TLS (2.6.1, body move {@code tls_required: true}, biasanya pindah
 * lintas data center). Sertifikat server diperiksa terhadap CA dan nama host: PostgreSQL {@code sslmode=verify-full},
 * MariaDB {@code sslMode=verify-full}. Tidak pernah turun ke koneksi tanpa TLS.
 * <p>
 * {@link #getCaPath()} dari {@code app.database.tls.ca-path} (nilai bersama per lingkungan di Consul
 * {@code config/application,<profile>}): file PEM CA server DB. Kosong = PostgreSQL memakai
 * {@code ~/.postgresql/root.crt} user proses, MariaDB memakai truststore JVM.
 */
public final class DatabaseTls {

    /** path file biasa saja: ditempel ke URL JDBC tanpa escape, jadi karakter URL (?, &amp;, =, #, %, spasi) ditolak */
    static final Pattern CA_PATH = Pattern.compile("^[A-Za-z0-9_./:\\\\-]{1,512}$");

    public static final DatabaseTls DEFAULT = new DatabaseTls(null);

    private final String caPath;

    private DatabaseTls(String caPath) {
        this.caPath = caPath;
    }

    /** @throws IllegalArgumentException bila path memuat karakter yang tidak aman di URL JDBC */
    public static DatabaseTls of(String caPath) {
        if (caPath == null || caPath.trim().isEmpty()) return DEFAULT;
        String path = caPath.trim();
        if (!CA_PATH.matcher(path).matches()) {
            throw new IllegalArgumentException("app.database.tls.ca-path tidak valid: hanya huruf, angka, _ . / : \\ -");
        }
        return new DatabaseTls(path);
    }

    /** null = CA baku driver */
    public String getCaPath() {
        return caPath;
    }
}
