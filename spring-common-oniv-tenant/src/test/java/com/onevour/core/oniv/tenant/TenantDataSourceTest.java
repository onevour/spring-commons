package com.onevour.core.oniv.tenant;

import com.onevour.core.registry.model.RegistryMove;
import com.onevour.core.registry.model.RegistryTenant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TenantDataSourceTest {

    private final DataSource main = mock(DataSource.class);
    private final DataSource tenantDb = mock(DataSource.class);
    private final TenantRouting routing = mock(TenantRouting.class);
    private final TenantDataSource dataSource = new TenantDataSource(main, routing);

    @AfterEach
    void tearDown() {
        TenantContext.clear();
    }

    private RoutedTenant tenant(String status) {
        RegistryTenant registry = new RegistryTenant();
        registry.setTenantKey("4-A");
        registry.setStatus(status);
        RoutedTenant routed = new RoutedTenant(registry, null);
        when(routing.require("4-A")).thenReturn(routed);
        when(routing.dataSource(routed)).thenReturn(tenantDb);
        return routed;
    }

    @Test
    void shouldUseMainDatabaseWhenNoTenant() throws SQLException {
        // Arrange
        Connection connection = mock(Connection.class);
        when(main.getConnection()).thenReturn(connection);

        // Act + Assert
        assertThat(dataSource.getConnection()).isSameAs(connection);
    }

    @Test
    void shouldUseTenantDatabaseAndReadOnlyWhenTenantIsReadOnly() throws SQLException {
        // Arrange
        tenant("READ_ONLY");
        Connection connection = mock(Connection.class);
        when(tenantDb.getConnection()).thenReturn(connection);

        // Act
        Connection result = TenantContext.call("4-A", () -> {
            try {
                return dataSource.getConnection();
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });

        // Assert
        assertThat(result).isSameAs(connection);
        verify(connection).setReadOnly(true);
        assertThat(TenantContext.current()).isNull();
    }

    @Test
    void shouldRefuseSuspendedTenant() throws SQLException {
        // Arrange
        tenant("SUSPENDED");
        TenantContext.set("4-A");

        // Act + Assert
        assertThat(catchThrowableOfType(dataSource::getConnection, TenantDatabaseException.class).getStatus()).isEqualTo(423);
        verify(tenantDb, never()).getConnection();
    }

    @Test
    void shouldRefuseReadAndWriteWhenTenantIsBeingMoved() throws SQLException {
        // Arrange
        RoutedTenant routed = tenant("ACTIVE");
        RegistryMove move = new RegistryMove();
        move.setStatus(RegistryMove.MOVING);
        routed.getTenant().setMove(move);
        TenantContext.set("4-A");

        // Act
        TenantDatabaseException refused = catchThrowableOfType(dataSource::getConnection, TenantDatabaseException.class);

        // Assert
        assertThat(refused.getStatus()).isEqualTo(503);
        verify(tenantDb, never()).getConnection();
    }

    @Test
    void shouldUseChosenDatabaseWhenAppWorksPerDatabase() throws SQLException {
        // Arrange
        Connection connection = mock(Connection.class);
        when(routing.databaseDataSource("shared2")).thenReturn(tenantDb);
        when(tenantDb.getConnection()).thenReturn(connection);

        // Act
        Connection result = TenantContext.callInDatabase("shared2", () -> {
            try {
                return dataSource.getConnection();
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
        });

        // Assert
        assertThat(result).isSameAs(connection);
        assertThat(TenantContext.currentDatabase()).isNull();
        verify(main, never()).getConnection();
    }
}
