package com.onevour.core.oniv.tenant.dialect;

import java.util.Arrays;
import java.util.List;

/** PostgreSQL (ERP, HR): database tenant dimiliki user runtime aplikasi, tertutup untuk PUBLIC. */
public class PostgresDialect implements DatabaseDialect {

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
        return "DROP DATABASE IF EXISTS \"" + DatabaseDialect.requireName(database) + "\"";
    }
}
