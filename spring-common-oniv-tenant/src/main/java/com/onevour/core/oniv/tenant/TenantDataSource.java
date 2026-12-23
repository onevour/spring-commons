package com.onevour.core.oniv.tenant;

import org.springframework.jdbc.datasource.AbstractDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * DataSource utama aplikasi (bean "dataSource"): koneksi ke database tenant {@link TenantContext#current()}, atau ke
 * database utama bila tidak ada tenant. Tenant yang sedang pindah DB (maintenance) ditolak 503; READ_ONLY mendapat
 * koneksi read-only, kecuali selama perintah provisioning oniv ({@link TenantContext#isProvisioning()}).
 */
public class TenantDataSource extends AbstractDataSource {

    private final DataSource main;

    private final TenantRouting routing;

    public TenantDataSource(DataSource main, TenantRouting routing) {
        this.main = main;
        this.routing = routing;
    }

    @Override
    public Connection getConnection() throws SQLException {
        return open(null, null);
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return open(username, password);
    }

    private Connection open(String username, String password) throws SQLException {
        String tenantKey = TenantContext.current();
        if (tenantKey == null) {
            String dbKey = TenantContext.currentDatabase();
            DataSource target = dbKey == null ? main : routing.databaseDataSource(dbKey);
            return username == null ? target.getConnection() : target.getConnection(username, password);
        }
        RoutedTenant tenant = routing.require(tenantKey);
        if (!tenant.isUsable()) {
            throw new TenantDatabaseException(423, "tenant " + tenantKey + " " + tenant.getTenant().getStatus());
        }
        if (tenant.isMoving()) {
            throw new TenantDatabaseException(503, "tenant " + tenantKey + " sedang maintenance (pindah database)");
        }
        DataSource dataSource = routing.dataSource(tenant);
        Connection connection = username == null ? dataSource.getConnection() : dataSource.getConnection(username, password);
        if (tenant.isReadOnly() && !TenantContext.isProvisioning()) connection.setReadOnly(true);
        return connection;
    }

    public DataSource getMain() {
        return main;
    }
}
