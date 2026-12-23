package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.Engine;
import com.onevour.core.oniv.tenant.NodeCatalog;
import com.onevour.core.oniv.tenant.NodeCredentials;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantContext;
import com.onevour.core.oniv.tenant.TenantDataSource;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.move.TenantMoveService;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionHeadOfficeRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSuspendRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionHeadOfficeResult;
import com.onevour.core.registry.model.RegistryTenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.sql.DataSource;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** POST /tenants/{id}/head-office: cek pemilik di registry, hook aplikasi di dalam TenantContext, 404 bila tidak ada hook */
class TenantHeadOfficeTest {

    private static final String KEY = "0123456789abcdef0123";
    private static final String OLD_HO = "01OLDHO0000000000000000000";
    private static final String NEW_HO = "01NEWHO0000000000000000000";

    private final TenantRouting routing = mock(TenantRouting.class);
    private final TenantSeeder seeder = mock(TenantSeeder.class);
    private final DataSource dataSource = mock(DataSource.class);
    private final TenantProvisioningService service = new TenantProvisioningService(routing,
            new NodeCatalog(Engine.POSTGRESQL, NodeCredentials.local("dev", "dev")), mock(TenantDatabaseCreator.class),
            mock(TenantSchema.class), seeder);

    @BeforeEach
    void setUp() {
        RegistryTenant registry = new RegistryTenant();
        registry.setTenantKey("T001");
        registry.setOnivTenantId(OLD_HO);
        registry.setStatus("READ_ONLY");
        when(routing.find("T001")).thenReturn(Optional.of(new RoutedTenant(registry, null)));
        when(routing.dataSource(any(RoutedTenant.class))).thenReturn(dataSource);
    }

    @Test
    void shouldCallAppHookInsideTenantContextWhenRegistryOwnerIsOldHeadOffice() {
        // Arrange
        String[] seen = new String[1];
        when(seeder.headOfficeMoved(eq(dataSource), any(RoutedTenant.class), any(ProvisionHeadOfficeRequest.class))).thenAnswer(i -> {
            seen[0] = TenantContext.current();
            return new ProvisionHeadOfficeResult(ProvisionHeadOfficeResult.DONE);
        });

        // Act
        ProvisionHeadOfficeResult result = service.headOffice("T001", request(OLD_HO, NEW_HO));

        // Assert
        assertThat(result.getStatus()).isEqualTo(ProvisionHeadOfficeResult.DONE);
        assertThat(seen[0]).isEqualTo("T001");
    }

    @Test
    void shouldLetAppHookWriteThroughAppDataSourceWhileTenantIsReadOnly() throws Exception {
        // Arrange: aplikasi seperti ERP menulis lewat JPA (DataSource utama aplikasi), bukan lewat [dataSource] hook
        RoutedTenant tenant = routing.find("T001").orElseThrow();
        when(routing.require("T001")).thenReturn(tenant);
        TenantDataSource appDataSource = new TenantDataSource(mock(DataSource.class), routing);
        java.sql.Connection hookConnection = mock(java.sql.Connection.class);
        java.sql.Connection requestConnection = mock(java.sql.Connection.class);
        when(dataSource.getConnection()).thenReturn(hookConnection, requestConnection);
        when(seeder.headOfficeMoved(eq(dataSource), any(RoutedTenant.class), any(ProvisionHeadOfficeRequest.class))).thenAnswer(i -> {
            appDataSource.getConnection().close();
            return new ProvisionHeadOfficeResult(ProvisionHeadOfficeResult.DONE);
        });

        // Act
        service.headOffice("T001", request(OLD_HO, NEW_HO));
        TenantContext.call("T001", () -> {
            try {
                return appDataSource.getConnection();
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException(e);
            }
        });

        // Assert: hook boleh menulis; request biasa sesudahnya tetap hanya-baca
        org.mockito.Mockito.verify(hookConnection, org.mockito.Mockito.never()).setReadOnly(true);
        org.mockito.Mockito.verify(requestConnection).setReadOnly(true);
        assertThat(TenantContext.isProvisioning()).isFalse();
    }

    @Test
    void shouldLetStatusHookWriteThroughAppDataSourceWhenOnivMakesTenantReadOnly() throws Exception {
        // Arrange: HR menyalin status ke sys_tenant lewat JdbcTemplate aplikasi saat oniv mengirim suspend READ_ONLY
        RoutedTenant tenant = routing.find("T001").orElseThrow();
        when(routing.require("T001")).thenReturn(tenant);
        when(routing.evict("T001")).thenReturn(Optional.of(tenant));
        TenantDataSource appDataSource = new TenantDataSource(mock(DataSource.class), routing);
        java.sql.Connection hookConnection = mock(java.sql.Connection.class);
        when(dataSource.getConnection()).thenReturn(hookConnection);
        org.mockito.Mockito.doAnswer(i -> {
            appDataSource.getConnection().close();
            return null;
        }).when(seeder).statusChanged(eq(dataSource), any(RoutedTenant.class), eq("READ_ONLY"));
        ProvisionSuspendRequest request = new ProvisionSuspendRequest();
        request.setMode("READ_ONLY");

        // Act
        service.suspend("T001", request);

        // Assert
        org.mockito.Mockito.verify(hookConnection, org.mockito.Mockito.never()).setReadOnly(true);
        assertThat(TenantContext.isProvisioning()).isFalse();
    }

    @Test
    void shouldAcceptReverseDirectionForCancel() {
        // Arrange
        when(seeder.headOfficeMoved(eq(dataSource), any(RoutedTenant.class), any(ProvisionHeadOfficeRequest.class)))
                .thenReturn(new ProvisionHeadOfficeResult(ProvisionHeadOfficeResult.ALREADY_DONE));

        // Act
        ProvisionHeadOfficeResult result = service.headOffice("T001", request(NEW_HO, OLD_HO));

        // Assert
        assertThat(result.getStatus()).isEqualTo(ProvisionHeadOfficeResult.ALREADY_DONE);
    }

    @Test
    void shouldRefuseWhenRegistryOwnerIsAnotherTenant() {
        // Act + Assert
        assertThatThrownBy(() -> service.headOffice("T001", request("01OTHER000000000000000000A", NEW_HO)))
                .isInstanceOf(TenantDatabaseException.class)
                .hasMessageContaining("TENANT_MISMATCH");
        verify(seeder, never()).headOfficeMoved(any(), any(), any());
    }

    @Test
    void shouldRefuseRequestWithoutSiteIds() {
        // Arrange
        ProvisionHeadOfficeRequest request = request(OLD_HO, NEW_HO);
        request.setToSiteId(" ");

        // Act + Assert
        assertThatThrownBy(() -> service.headOffice("T001", request)).isInstanceOf(TenantDatabaseException.class);
        verify(seeder, never()).headOfficeMoved(any(), any(), any());
    }

    @Test
    void shouldAnswer404NotImplementedWhenAppHasNoHeadOfficeHook() throws Exception {
        // Arrange
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new ProvisioningController(new ProvisioningKeyGuard(KEY), service,
                mock(TenantMoveService.class), mock(TenantPurgeService.class))).build();
        when(seeder.headOfficeMoved(any(), any(), any())).thenThrow(new NotSupportedException("head office"));

        // Act + Assert
        mvc.perform(post("/api/internal/provisioning/tenants/T001/head-office").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"move_id\":\"m-1\",\"from_tenant_id\":\"" + OLD_HO + "\",\"to_tenant_id\":\"" + NEW_HO
                                + "\",\"from_site_id\":\"T00101\",\"to_site_id\":\"T00103\",\"reason\":\"pindah\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value(NotSupportedException.ERROR));
    }

    @Test
    void shouldNotImplementHeadOfficeByDefault() {
        // Arrange
        TenantSeeder app = mock(TenantSeeder.class, org.mockito.Mockito.CALLS_REAL_METHODS);

        // Act + Assert
        assertThatThrownBy(() -> app.headOfficeMoved(dataSource, null, request(OLD_HO, NEW_HO)))
                .isInstanceOf(NotSupportedException.class);
    }

    private static ProvisionHeadOfficeRequest request(String from, String to) {
        ProvisionHeadOfficeRequest request = new ProvisionHeadOfficeRequest();
        request.setMoveId("m-1");
        request.setFromTenantId(from);
        request.setToTenantId(to);
        request.setFromSiteId("T00101");
        request.setToSiteId("T00103");
        request.setReason("pindah kantor pusat");
        return request;
    }
}
