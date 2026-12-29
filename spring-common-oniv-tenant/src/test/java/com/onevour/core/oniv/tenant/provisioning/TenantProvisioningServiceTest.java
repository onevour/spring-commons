package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.DatabasePlacement;
import com.onevour.core.oniv.tenant.Engine;
import com.onevour.core.oniv.tenant.NodeCatalog;
import com.onevour.core.oniv.tenant.NodeCredentials;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantDatabaseException;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSuspendRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantResult;
import com.onevour.core.registry.model.RegistryMove;
import com.onevour.core.registry.model.RegistryTenant;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.sql.DataSource;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class TenantProvisioningServiceTest {

    private final TenantRouting routing = mock(TenantRouting.class);
    private final NodeCatalog catalog = new NodeCatalog(Engine.MARIADB, NodeCredentials.local("dev", "dev"));
    private final TenantDatabaseCreator creator = mock(TenantDatabaseCreator.class);
    private final TenantSchema schema = mock(TenantSchema.class);
    private final TenantSeeder seeder = mock(TenantSeeder.class);
    private final DataSource dataSource = mock(DataSource.class);
    private final TenantProvisioningService service = new TenantProvisioningService(routing, catalog, creator, schema, seeder);

    private static ProvisionTenantRequest request() {
        Map<String, Object> database = new LinkedHashMap<>();
        database.put("key", "n1-shared");
        database.put("name", "csa_shared");
        database.put("engine", "mariadb");
        database.put("host", "mariadb-csa-n1");
        database.put("port", 3306);
        database.put("tier", "SHARED");
        ProvisionTenantRequest request = new ProvisionTenantRequest();
        request.setTenantId("oniv-1");
        request.setCompanyCode("4");
        request.setDatabase(database);
        return request;
    }

    private static ProvisionTenantResult result(String externalId) {
        ProvisionTenantResult result = new ProvisionTenantResult();
        result.setExternalId(externalId);
        return result;
    }

    @Test
    void shouldCreateDatabaseMigrateSeedAndRememberTenantWhenNew() {
        // Arrange
        when(routing.findByOnivTenantId("oniv-1")).thenReturn(Optional.empty());
        when(routing.dataSource(any(RoutedTenant.class))).thenReturn(dataSource);
        ProvisionTenantResult seeded = result("4-JTS0011");
        seeded.setSiteId("JTS0011");
        when(seeder.seed(eq(dataSource), any(RoutedTenant.class), any(ProvisionTenantRequest.class))).thenReturn(seeded);

        // Act
        ProvisionTenantResult result = service.create(request());

        // Assert
        assertThat(result.getExternalId()).isEqualTo("4-JTS0011");
        ArgumentCaptor<DatabasePlacement> placement = ArgumentCaptor.forClass(DatabasePlacement.class);
        verify(creator).ensure(placement.capture());
        assertThat(placement.getValue().poolKey()).isEqualTo("n1-shared/csa_shared");
        verify(schema).migrate(eq(dataSource), any(RoutedTenant.class));
        ArgumentCaptor<RegistryTenant> remembered = ArgumentCaptor.forClass(RegistryTenant.class);
        verify(routing).put(remembered.capture());
        assertThat(remembered.getValue().getTenantKey()).isEqualTo("4-JTS0011");
        assertThat(remembered.getValue().getOnivTenantId()).isEqualTo("oniv-1");
        assertThat(remembered.getValue().getModifiedDate()).isZero();
        assertThat(remembered.getValue().getSiteId()).isEqualTo("JTS0011");
    }

    @Test
    void shouldSeedInsideTenantContextWhenAppKnowsKeyBeforeSeed() {
        // Arrange
        when(routing.findByOnivTenantId("oniv-1")).thenReturn(Optional.empty());
        when(routing.dataSource(any(RoutedTenant.class))).thenReturn(dataSource);
        when(seeder.tenantKey(any(ProvisionTenantRequest.class))).thenReturn("4-JTS0011");
        String[] seen = new String[1];
        when(seeder.seed(eq(dataSource), any(RoutedTenant.class), any(ProvisionTenantRequest.class))).thenAnswer(i -> {
            seen[0] = com.onevour.core.oniv.tenant.TenantContext.current();
            return result("4-JTS0011");
        });

        // Act
        service.create(request());

        // Assert
        assertThat(seen[0]).isEqualTo("4-JTS0011");
        assertThat(com.onevour.core.oniv.tenant.TenantContext.current()).isNull();
        ArgumentCaptor<RegistryTenant> remembered = ArgumentCaptor.forClass(RegistryTenant.class);
        verify(routing).put(remembered.capture());
        assertThat(remembered.getValue().getTenantKey()).isEqualTo("4-JTS0011");
    }

    @Test
    void shouldRegisterSiteTenantOnParentDatabaseWhenAppIsSiteKeyed() {
        // Arrange
        RegistryTenant parent = new RegistryTenant();
        parent.setTenantKey("4-HO");
        parent.setCompanyId("4");
        RoutedTenant routedParent = new RoutedTenant(parent, null);
        when(routing.find("4-HO")).thenReturn(Optional.of(routedParent));
        when(routing.find("4-JKT")).thenReturn(Optional.empty());
        when(routing.put(any(RegistryTenant.class))).thenAnswer(i -> new RoutedTenant(i.getArgument(0), null));
        when(routing.dataSource(any(RoutedTenant.class))).thenReturn(dataSource);
        when(seeder.siteTenantKey(eq(routedParent), any())).thenReturn("4-JKT");
        com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSiteRequest site = new com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSiteRequest();
        site.setTenantId("oniv-2");
        String[] seen = new String[1];
        when(seeder.addSite(eq(dataSource), any(RoutedTenant.class), eq(site))).thenAnswer(i -> {
            seen[0] = com.onevour.core.oniv.tenant.TenantContext.current();
            return null;
        });

        // Act
        service.addSite("4-HO", site);

        // Assert
        assertThat(seen[0]).isEqualTo("4-JKT");
        ArgumentCaptor<RegistryTenant> registered = ArgumentCaptor.forClass(RegistryTenant.class);
        verify(routing).put(registered.capture());
        assertThat(registered.getValue().getOnivTenantId()).isEqualTo("oniv-2");
        assertThat(registered.getValue().getCompanyId()).isEqualTo("4");
    }

    @Test
    void shouldKeepRegisteredDatabaseWhenCreateIsRepeated() {
        // Arrange
        RegistryTenant registered = new RegistryTenant();
        registered.setTenantKey("4-JTS0011");
        DatabasePlacement old = new DatabasePlacement("n0", "csa_old", Engine.MARIADB, "old-host", 3306, null);
        when(routing.findByOnivTenantId("oniv-1")).thenReturn(Optional.of(new RoutedTenant(registered, old)));
        when(routing.dataSource(any(RoutedTenant.class))).thenReturn(dataSource);
        when(seeder.seed(eq(dataSource), any(RoutedTenant.class), any(ProvisionTenantRequest.class))).thenReturn(result("4-JTS0011"));

        // Act
        service.create(request());

        // Assert
        verify(creator).ensure(old);
        verify(routing, never()).put(any(RegistryTenant.class));
    }

    @Test
    void shouldRefuseCreateWithoutTenantIdOrExternalId() {
        // Arrange
        ProvisionTenantRequest noId = request();
        noId.setTenantId(" ");
        when(routing.findByOnivTenantId("oniv-1")).thenReturn(Optional.empty());
        when(routing.dataSource(any(RoutedTenant.class))).thenReturn(dataSource);
        when(seeder.seed(eq(dataSource), any(RoutedTenant.class), any(ProvisionTenantRequest.class))).thenReturn(result(null));

        // Act + Assert
        assertThat(catchThrowableOfType(() -> service.create(noId), TenantDatabaseException.class).getStatus()).isEqualTo(400);
        assertThat(catchThrowableOfType(() -> service.create(request()), IllegalStateException.class)).hasMessageContaining("external_id");
    }

    @Test
    void shouldFindTenantByOnivIdWhenPathIsNotTenantKey() {
        // Arrange
        RegistryTenant registered = new RegistryTenant();
        registered.setTenantKey("4-JTS0011");
        RoutedTenant routed = new RoutedTenant(registered, null);
        when(routing.find("oniv-1")).thenReturn(Optional.empty());
        when(routing.findByOnivTenantId("oniv-1")).thenReturn(Optional.of(routed));

        // Act + Assert
        assertThat(service.require("oniv-1")).isSameAs(routed);
        when(routing.findByOnivTenantId("nope")).thenReturn(Optional.empty());
        when(routing.find("nope")).thenReturn(Optional.empty());
        assertThat(catchThrowableOfType(() -> service.require("nope"), TenantDatabaseException.class).getStatus()).isEqualTo(404);
    }

    @Test
    void shouldReadRegistryAgainThenCallHookWhenSuspended() {
        // Arrange
        RegistryTenant registered = new RegistryTenant();
        registered.setTenantKey("4-A");
        RoutedTenant routed = new RoutedTenant(registered, null);
        when(routing.find("4-A")).thenReturn(Optional.of(routed));
        when(routing.evict("4-A")).thenReturn(Optional.of(routed));
        when(routing.dataSource(routed)).thenReturn(dataSource);
        ProvisionSuspendRequest request = new ProvisionSuspendRequest();
        request.setMode("read_only");

        // Act
        service.suspend("4-A", request);

        // Assert
        verify(seeder).statusChanged(dataSource, routed, "READ_ONLY");
        request.setMode("DELETED");
        assertThat(catchThrowableOfType(() -> service.suspend("4-A", request), TenantDatabaseException.class).getStatus()).isEqualTo(400);
    }

    @Test
    void shouldPassTheSiteToTheSeederWhenUserAccessChanges() {
        // Arrange
        RegistryTenant registered = new RegistryTenant();
        registered.setTenantKey("4-A");
        RoutedTenant routed = new RoutedTenant(registered, null);
        when(routing.find("4-A")).thenReturn(Optional.of(routed));
        when(routing.dataSource(routed)).thenReturn(dataSource);

        // Act
        service.userActive("4-A", "acc-1", "site-HO", false);

        // Assert
        verify(seeder).userActive(dataSource, routed, "acc-1", "site-HO", false);
    }

    @Test
    void shouldCallTheOldHookWhenApplicationDoesNotKnowSites() {
        // Arrange
        RoutedTenant routed = new RoutedTenant(new RegistryTenant(), null);
        TenantSeeder old = mock(TenantSeeder.class);
        doCallRealMethod().when(old).userActive(dataSource, routed, "acc-1", "site-HO", true);

        // Act
        old.userActive(dataSource, routed, "acc-1", "site-HO", true);

        // Assert
        verify(old).userActive(dataSource, routed, "acc-1", true);
    }

    @Test
    void shouldRefuseHookWithConflictWhenTenantIsBeingMoved() {
        // Arrange
        RegistryTenant registered = new RegistryTenant();
        registered.setTenantKey("4-A");
        RegistryMove move = new RegistryMove();
        move.setStatus(RegistryMove.MOVING);
        registered.setMove(move);
        RoutedTenant routed = new RoutedTenant(registered, null);
        when(routing.find("4-A")).thenReturn(Optional.of(routed));
        when(routing.evict("4-A")).thenReturn(Optional.of(routed));

        // Act
        TenantDatabaseException modules = catchThrowableOfType(() -> service.modules("4-A", java.util.Set.of("HR")), TenantDatabaseException.class);
        TenantDatabaseException resume = catchThrowableOfType(() -> service.resume("4-A"), TenantDatabaseException.class);

        // Assert
        assertThat(modules.getStatus()).isEqualTo(409);
        assertThat(resume.getStatus()).isEqualTo(409);
        assertThat(service.status("4-A").getMoveStatus()).isEqualTo(RegistryMove.MOVING);
        verifyNoInteractions(seeder);
    }
}
