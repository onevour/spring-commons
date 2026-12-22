package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.DatabasePlacement;
import com.onevour.core.oniv.tenant.NodeCatalog;
import com.onevour.core.oniv.tenant.Node;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.dialect.DatabaseDialect;
import com.onevour.core.oniv.tenant.MoveTlsException;
import com.onevour.core.vault.database.DbCredential;
import lombok.extern.slf4j.Slf4j;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Optional;
import java.util.Properties;

/**
 * Membuat database fisik tenant di node dengan user provisioner node (&lt;role&gt;-provisioner[-node]). Sudah ada = tidak
 * dibuat ulang, sehingga aman diulang.
 */
@Slf4j
public class TenantDatabaseCreator {

    /** cara membuka koneksi; tes menggantinya */
    public interface Connector {
        Connection open(String url, DbCredential credential) throws SQLException;
    }

    private final NodeCatalog catalog;

    private final Connector connector;

    public TenantDatabaseCreator(NodeCatalog catalog) {
        this(catalog, TenantDatabaseCreator::connect);
    }

    public TenantDatabaseCreator(NodeCatalog catalog, Connector connector) {
        this.catalog = catalog;
        this.connector = connector;
    }

    /** @return true bila database baru dibuat, false bila sudah ada */
    public boolean ensure(DatabasePlacement placement) {
        return ensure(placement, false);
    }

    /**
     * @param verifiedTls true = pindah DB tls_required (2.6.1): koneksi provisioner memakai TLS terverifikasi, gagal TLS
     *                    = {@link MoveTlsException} tanpa dicoba plaintext
     * @return true bila database baru dibuat, false bila sudah ada
     */
    public boolean ensure(DatabasePlacement placement, boolean verifiedTls) {
        Node node = catalog.learn(placement);
        DatabaseDialect dialect = node.getEngine().getDialect();
        String runtimeUser = catalog.runtime(node.getKey()).getUsername();
        DbCredential provisioner = catalog.provisioner(node.getKey());
        try (Connection connection = connector.open(serverUrl(node, verifiedTls), provisioner)) {
            if (exists(connection, dialect, placement.getName())) {
                log.info("database tenant {} sudah ada", placement.poolKey());
                return false;
            }
            try (Statement statement = connection.createStatement()) {
                for (String sql : dialect.createDatabase(placement.getName(), runtimeUser)) {
                    statement.execute(sql);
                }
            }
            log.info("database tenant {} dibuat di {}", placement.poolKey(), node);
            return true;
        } catch (SQLException e) {
            throw failure(e, verifiedTls, placement, "dibuat");
        }
    }

    /** database tenant masih ada di node */
    public boolean exists(DatabasePlacement placement) {
        return exists(placement, false);
    }

    /** {@link #exists(DatabasePlacement)}; verifiedTls seperti {@link #ensure(DatabasePlacement, boolean)} */
    public boolean exists(DatabasePlacement placement, boolean verifiedTls) {
        Node node = catalog.learn(placement);
        try (Connection connection = connector.open(serverUrl(node, verifiedTls), catalog.provisioner(node.getKey()))) {
            return exists(connection, node.getEngine().getDialect(), placement.getName());
        } catch (SQLException e) {
            throw failure(e, verifiedTls, placement, "dicek");
        }
    }

    private String serverUrl(Node node, boolean verifiedTls) {
        return verifiedTls ? node.verifiedServerUrl(catalog.getTls()) : node.serverUrl();
    }

    private static TenantDatabaseException failure(SQLException e, boolean verifiedTls, DatabasePlacement placement, String action) {
        if (verifiedTls) {
            Optional<MoveTlsException> tls = MoveTlsException.classify(e, placement.poolKey());
            if (tls.isPresent()) return tls.get();
        }
        return new TenantDatabaseException(503, "database " + placement.poolKey() + " tidak bisa " + action + ": " + e.getMessage(), e);
    }

    /**
     * hapus database tenant (purge) dengan user provisioner node; koneksi lain ke database itu diputus dulu.
     *
     * @return true bila database dihapus, false bila sudah tidak ada
     */
    public boolean drop(DatabasePlacement placement) {
        Node node = catalog.learn(placement);
        DatabaseDialect dialect = node.getEngine().getDialect();
        try (Connection connection = connector.open(node.serverUrl(), catalog.provisioner(node.getKey()))) {
            if (!exists(connection, dialect, placement.getName())) return false;
            try (Statement statement = connection.createStatement()) {
                statement.execute(dialect.dropDatabase(placement.getName()));
            }
            log.info("database tenant {} dihapus dari {}", placement.poolKey(), node);
            return true;
        } catch (SQLException e) {
            throw new TenantDatabaseException(503, "database " + placement.poolKey() + " tidak bisa dihapus: " + e.getMessage(), e);
        }
    }

    private static boolean exists(Connection connection, DatabaseDialect dialect, String database) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(dialect.existsQuery())) {
            statement.setString(1, database);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    private static Connection connect(String url, DbCredential credential) throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", credential.getUsername());
        properties.setProperty("password", credential.getPassword());
        return DriverManager.getConnection(url, properties);
    }
}
