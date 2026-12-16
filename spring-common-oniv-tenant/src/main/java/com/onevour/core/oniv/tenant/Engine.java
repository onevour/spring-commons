package com.onevour.core.oniv.tenant;

import com.onevour.core.oniv.tenant.dialect.DatabaseDialect;
import com.onevour.core.oniv.tenant.dialect.MariaDbDialect;
import com.onevour.core.oniv.tenant.dialect.PostgresDialect;

import java.util.Locale;

/** Engine database tenant. ERP dan HR memakai PostgreSQL, Salesman, CSA dan DRC memakai MariaDB. */
public enum Engine {

    POSTGRESQL(5432, new PostgresDialect()),
    MARIADB(3306, new MariaDbDialect());

    private final int defaultPort;

    private final DatabaseDialect dialect;

    Engine(int defaultPort, DatabaseDialect dialect) {
        this.defaultPort = defaultPort;
        this.dialect = dialect;
    }

    public int getDefaultPort() {
        return defaultPort;
    }

    public DatabaseDialect getDialect() {
        return dialect;
    }

    /** postgresql / postgres, mariadb / mysql; nilai lain ditolak 422 */
    public static Engine parse(String value) {
        String text = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
        switch (text) {
            case "postgresql":
            case "postgres":
                return POSTGRESQL;
            case "mariadb":
            case "mysql":
                return MARIADB;
            default:
                throw new TenantDatabaseException(422, "engine harus postgresql atau mariadb, bukan " + value);
        }
    }
}
