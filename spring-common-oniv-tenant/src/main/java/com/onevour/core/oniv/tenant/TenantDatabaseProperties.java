package com.onevour.core.oniv.tenant;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Satu-satunya config database aplikasi integrasi oniv (engineering-standard oniv-tenant-database.md). Tidak ada host,
 * URL, nama database, user, atau password: semuanya dari registry dan Vault. Nilai lain (refresh, cache, timeout,
 * pool) ditetapkan library.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "app.database")
public class TenantDatabaseProperties {

    /** postgresql (ERP, HR) atau mariadb (Salesman, CSA, DRC) */
    private Engine engine;

    private Vault vault = new Vault();

    /**
     * Flyway semua database tenant saat start (default true). false hanya untuk aplikasi yang riwayat Flyway tenant
     * lamanya belum cocok dengan skemanya (DRC); tenant baru tetap dimigrasi saat dibuat dan dipindah.
     */
    private boolean migrateOnStart = true;

    /**
     * SQL aplikasi yang dijalankan setelah SQL dialek di setiap koneksi baru (pool utama dan tenant), mis. HR
     * {@code SET app.time_zone = 'Asia/Jakarta'} untuk fungsi SQL app_now(). Kosong = hanya SQL dialek. PostgreSQL
     * menerima beberapa perintah dipisah ';'; MariaDB butuh allowMultiQueries.
     */
    private String sessionInitSql;

    /** TLS terverifikasi pindah DB tls_required (2.6.1); nilai bersama per lingkungan, bukan per aplikasi */
    private Tls tls = new Tls();

    /** hanya profil local (laptop, tes); profil lain menolak start bila diisi */
    private Local local = new Local();

    @Getter
    @Setter
    public static class Vault {

        /** role runtime node utama, mis. csa-express-api; node lain = &lt;role&gt;-&lt;node&gt; */
        private String role;
    }

    @Getter
    @Setter
    public static class Tls {

        /**
         * file PEM CA server DB untuk verifikasi sertifikat (PostgreSQL sslrootcert, MariaDB serverSslCert). Kosong =
         * PostgreSQL ~/.postgresql/root.crt, MariaDB truststore JVM
         */
        private String caPath;
    }

    @Getter
    @Setter
    public static class Local {

        /** URL JDBC database utama laptop, mis. jdbc:mariadb://localhost:3306/csa_express_local */
        private String url;

        private String username;

        private String password;

        public boolean isSet() {
            return url != null && !url.trim().isEmpty();
        }
    }
}
