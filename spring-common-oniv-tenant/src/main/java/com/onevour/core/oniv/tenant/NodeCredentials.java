package com.onevour.core.oniv.tenant;

import com.onevour.core.vault.database.DbCredential;
import com.zaxxer.hikari.HikariDataSource;
import com.onevour.core.vault.database.VaultDbCredentials;

import java.time.Duration;
import java.util.Objects;

/**
 * User database per node. Dev / prod: role static Vault dengan pola baku. Laptop: satu user lokal untuk semua node.
 * <ul>
 * <li>runtime: &lt;role&gt; di node utama, &lt;role&gt;-&lt;node&gt; di node lain (satu per aplikasi per node)</li>
 * <li>provisioner: &lt;role&gt;-provisioner di node utama, &lt;role&gt;-provisioner-&lt;node&gt; di node lain. Satu per
 * aplikasi per node, karena kunci node (n1-shared, ...) berlaku per produk: n1-shared CSA dan n1-shared Salesman adalah
 * server berbeda.</li>
 * </ul>
 */
public interface NodeCredentials {

    String PROVISIONER = "provisioner";

    /** user runtime aplikasi di node: pool, Flyway, pindah data */
    DbCredential runtime(String nodeKey, boolean main);

    /** user yang membuat / menghapus database tenant di node */
    DbCredential provisioner(String nodeKey, boolean main);

    /** pasang user runtime ke pool; versi Vault ikut mengganti user setiap rotasi */
    default void bind(String nodeKey, boolean main, HikariDataSource pool) {
        DbCredential credential = runtime(nodeKey, main);
        pool.setUsername(credential.getUsername());
        pool.setPassword(credential.getPassword());
    }

    /** lepas pool yang ditutup */
    default void unbind(String nodeKey, boolean main, HikariDataSource pool) {
    }

    /** nama role Vault runtime node */
    static String runtimeRole(String base, String nodeKey, boolean main) {
        return main ? base : base + "-" + DatabasePlacement.normalizeKey(nodeKey);
    }

    /** nama role Vault provisioner node */
    static String provisionerRole(String base, String nodeKey, boolean main) {
        String provisioner = base + "-" + PROVISIONER;
        return main ? provisioner : provisioner + "-" + DatabasePlacement.normalizeKey(nodeKey);
    }

    /** dev / prod */
    static NodeCredentials vault(VaultDbCredentials vault, String role) {
        Objects.requireNonNull(vault, "vault");
        if (role == null || role.trim().isEmpty()) throw new IllegalStateException("app.database.vault.role wajib diisi");
        return new NodeCredentials() {
            @Override
            public DbCredential runtime(String nodeKey, boolean main) {
                return vault.credential(runtimeRole(role.trim(), nodeKey, main));
            }

            @Override
            public DbCredential provisioner(String nodeKey, boolean main) {
                return vault.credential(provisionerRole(role.trim(), nodeKey, main));
            }

            @Override
            public void bind(String nodeKey, boolean main, HikariDataSource pool) {
                vault.bind(runtimeRole(role.trim(), nodeKey, main), pool);
            }

            @Override
            public void unbind(String nodeKey, boolean main, HikariDataSource pool) {
                vault.unbind(runtimeRole(role.trim(), nodeKey, main), pool);
            }
        };
    }

    /** laptop dan tes: satu user untuk semua node, sekaligus provisioner */
    static NodeCredentials local(String username, String password) {
        DbCredential credential = new DbCredential(username, password, Duration.ZERO);
        return new NodeCredentials() {
            @Override
            public DbCredential runtime(String nodeKey, boolean main) {
                return credential;
            }

            @Override
            public DbCredential provisioner(String nodeKey, boolean main) {
                return credential;
            }
        };
    }
}
