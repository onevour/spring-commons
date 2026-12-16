package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.DatabasePlacement;
import com.onevour.core.oniv.tenant.Engine;
import com.onevour.core.oniv.tenant.NodeCatalog;
import com.onevour.core.oniv.tenant.NodeCredentials;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TenantDatabaseCreatorTest {

    private final NodeCatalog catalog = new NodeCatalog(Engine.POSTGRESQL, NodeCredentials.local("app", "secret"));
    private final Connection connection = mock(Connection.class);
    private final PreparedStatement exists = mock(PreparedStatement.class);
    private final ResultSet result = mock(ResultSet.class);
    private final Statement statement = mock(Statement.class);
    private final DatabasePlacement placement = new DatabasePlacement("pg-1", "erp_t1", Engine.POSTGRESQL, "pg", null, null);

    private TenantDatabaseCreator creator(String[] url) throws SQLException {
        when(connection.prepareStatement(anyString())).thenReturn(exists);
        when(exists.executeQuery()).thenReturn(result);
        when(connection.createStatement()).thenReturn(statement);
        return new TenantDatabaseCreator(catalog, (u, credential) -> {
            url[0] = u;
            return connection;
        });
    }

    @Test
    void shouldCreateDatabaseWhenMissing() throws SQLException {
        // Arrange
        String[] url = new String[1];
        TenantDatabaseCreator creator = creator(url);
        when(result.next()).thenReturn(false);

        // Act
        boolean created = creator.ensure(placement);

        // Assert
        assertThat(created).isTrue();
        assertThat(url[0]).isEqualTo("jdbc:postgresql://pg:5432/postgres");
        verify(statement).execute("CREATE DATABASE \"erp_t1\" OWNER \"app\" ENCODING 'UTF8'");
        verify(statement).execute("REVOKE ALL ON DATABASE \"erp_t1\" FROM PUBLIC");
    }

    @Test
    void shouldSkipWhenDatabaseExists() throws SQLException {
        // Arrange
        TenantDatabaseCreator creator = creator(new String[1]);
        when(result.next()).thenReturn(true);

        // Act + Assert
        assertThat(creator.ensure(placement)).isFalse();
        verify(statement, never()).execute(anyString());
    }

    @Test
    void shouldAnswer503WhenNodeUnreachable() {
        // Arrange
        TenantDatabaseCreator creator = new TenantDatabaseCreator(catalog, (u, c) -> {
            throw new SQLException("connection refused");
        });

        // Act + Assert
        assertThat(catchThrowableOfType(() -> creator.ensure(placement), TenantDatabaseException.class).getStatus()).isEqualTo(503);
    }
}
