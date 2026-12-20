package com.onevour.core.oniv.tenant;

import com.onevour.core.registry.RegistryClient;
import com.onevour.core.registry.TenantCache;
import com.onevour.core.registry.TenantChangeListener;
import com.onevour.core.registry.model.RegistryDatabase;
import com.onevour.core.registry.model.RegistryMove;
import com.onevour.core.registry.model.RegistryNode;
import com.onevour.core.registry.model.RegistrySite;
import com.onevour.core.registry.model.RegistryTenant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;

class TenantRoutingTest {

    private final TenantCache cache = mock(TenantCache.class);
    private final RegistryClient client = mock(RegistryClient.class);
    private final NodeCatalog catalog = new NodeCatalog(Engine.MARIADB, NodeCredentials.local("dev", "dev"));
    private final List<String> opened = new ArrayList<>();
    private final List<String> closed = new ArrayList<>();
    private TenantRouting routing;
    private TenantChangeListener listener;

    private final TenantPools pools = new TenantPools(catalog) {
        @Override
        protected DataSource open(Node node, String database) {
            opened.add(node.getKey() + "/" + database);
            return mock(DataSource.class);
        }

        @Override
        protected void release(String nodeKey, DataSource dataSource) {
            closed.add(nodeKey);
        }
    };

    @BeforeEach
    void setUp() {
        routing = new TenantRouting(cache, client, catalog, pools);
        ArgumentCaptor<TenantChangeListener> captor = ArgumentCaptor.forClass(TenantChangeListener.class);
        verify(cache).addListener(captor.capture());
        listener = captor.getValue();
    }

    static RegistryTenant tenant(String key, String status, String nodeKey, String database) {
        RegistryTenant tenant = new RegistryTenant();
        tenant.setTenantKey(key);
        tenant.setStatus(status);
        if (nodeKey != null) {
            RegistryNode node = new RegistryNode();
            node.setNodeKey(nodeKey);
            node.setEngine("mariadb");
            node.setHost("mariadb-" + nodeKey);
            node.setPort(3306);
            node.setTier("SHARED");
            RegistryDatabase db = new RegistryDatabase();
            db.setDbKey(database);
            db.setDatabaseName(database);
            db.setNode(node);
            tenant.setDatabase(db);
        }
        return tenant;
    }

    @Test
    void shouldShareOnePoolWhenTenantsUseSameDatabase() {
        // Arrange
        when(cache.find("4-A")).thenReturn(Optional.of(tenant("4-A", "ACTIVE", "n1-shared", "csa_shared")));
        when(cache.find("4-B")).thenReturn(Optional.of(tenant("4-B", "ACTIVE", "n1-shared", "csa_shared")));

        // Act
        DataSource a = routing.dataSource("4-A");
        DataSource b = routing.dataSource("4-B");

        // Assert
        assertThat(a).isSameAs(b);
        assertThat(opened).containsExactly("n1-shared/csa_shared");
        assertThat(catalog.find("n1-shared")).isPresent();
    }

    @Test
    void shouldRefuseRequestWhenTenantIsUnknownSuspendedOrWithoutDatabase() {
        // Arrange
        when(cache.find("NOPE")).thenReturn(Optional.empty());
        when(cache.find("4-S")).thenReturn(Optional.of(tenant("4-S", "SUSPENDED", "n1", "x")));
        when(cache.find("4-N")).thenReturn(Optional.of(tenant("4-N", "ACTIVE", null, null)));

        // Act + Assert
        assertThat(catchThrowableOfType(() -> routing.dataSource("NOPE"), TenantDatabaseException.class).getStatus()).isEqualTo(404);
        assertThat(catchThrowableOfType(() -> routing.dataSource("4-S"), TenantDatabaseException.class).getStatus()).isEqualTo(423);
        assertThat(catchThrowableOfType(() -> routing.dataSource("4-N"), TenantDatabaseException.class).getStatus()).isEqualTo(409);
    }

    @Test
    void shouldBeReadOnlyWhileMoving() {
        // Arrange
        RegistryTenant moving = tenant("4-M", "ACTIVE", "n1", "x");
        RegistryMove move = new RegistryMove();
        move.setStatus(RegistryMove.MOVING);
        moving.setMove(move);
        when(cache.find("4-M")).thenReturn(Optional.of(moving));

        // Act + Assert
        assertThat(routing.require("4-M").isReadOnly()).isTrue();
    }

    @Test
    void shouldRouteSiteKeyToCompanyDatabaseWithStricterStatus() {
        // Arrange
        RegistryTenant company = tenant("12", "ACTIVE", "n1", "drc_12");
        company.setSiteId("HO");
        when(cache.find("12")).thenReturn(Optional.of(company));
        when(cache.find("12-HO")).thenReturn(Optional.empty());
        when(cache.find("12-BDG")).thenReturn(Optional.empty());
        when(cache.find("12-XX")).thenReturn(Optional.empty());
        when(client.sites("12")).thenReturn(Arrays.asList(site("BDG", "SUSPENDED")));

        // Act
        RoutedTenant head = routing.require("12-HO");
        RoutedTenant branch = routing.require("12-BDG");

        // Assert
        assertThat(head.getTenantKey()).isEqualTo("12-HO");
        assertThat(head.getPlacement().poolKey()).isEqualTo("n1/drc_12");
        assertThat(head.isActive()).isTrue();
        assertThat(branch.isUsable()).isFalse();
        assertThat(routing.find("12-XX")).isEmpty();
        assertThat(routing.find("12-BDG")).isPresent();
        verify(client, times(1)).sites("12");
        assertThat(routing.sites(routing.require("12"))).extracting(RoutedTenant::getTenantKey).containsExactly("12-HO", "12-BDG");
    }

    @Test
    void shouldGiveEachSiteItsOwnModulesAndLimitsOverCompanyAttributes() {
        // Arrange: langganan per site; company = gabungan, site S001 dan site utama HO punya atribut sendiri
        RegistryTenant company = tenant("12", "ACTIVE", "n1", "hr_12");
        company.setSiteId("HO");
        Map<String, Object> companyAttributes = new java.util.LinkedHashMap<>();
        companyAttributes.put("modules", Arrays.asList("HR_ATTENDANCE", "HR_PAYROLL"));
        companyAttributes.put("time_zone", "Asia/Jakarta");
        company.setAttributes(companyAttributes);
        when(cache.find("12")).thenReturn(Optional.of(company));
        when(cache.find("12-HO")).thenReturn(Optional.empty());
        when(cache.find("12-S001")).thenReturn(Optional.empty());
        RegistrySite head = site("HO", "ACTIVE");
        head.setAttributes(java.util.Collections.singletonMap("modules", Arrays.asList("HR_ATTENDANCE")));
        RegistrySite branch = site("S001", "ACTIVE");
        branch.setAttributes(java.util.Collections.singletonMap("modules", Arrays.asList("HR_PAYROLL")));
        when(client.sites("12")).thenReturn(Arrays.asList(head, branch));

        // Act
        RoutedTenant ho = routing.require("12-HO");
        RoutedTenant s001 = routing.require("12-S001");

        // Assert
        assertThat(ho.getTenant().getAttributes()).containsEntry("modules", Arrays.asList("HR_ATTENDANCE"))
                .containsEntry("time_zone", "Asia/Jakarta");
        assertThat(s001.getTenant().getAttributes()).containsEntry("modules", Arrays.asList("HR_PAYROLL"))
                .containsEntry("time_zone", "Asia/Jakarta");
        assertThat(routing.require("12").getTenant().getAttributes())
                .containsEntry("modules", Arrays.asList("HR_ATTENDANCE", "HR_PAYROLL"));
    }

    private static RegistrySite site(String siteId, String status) {
        RegistrySite site = new RegistrySite();
        site.setSiteId(siteId);
        site.setStatus(status);
        return site;
    }

    @Test
    void shouldGiveJobsOnlyUsableTenantsThatAreNotMoving() {
        // Arrange
        RegistryTenant moving = tenant("4-M", "ACTIVE", "n1", "x");
        RegistryMove move = new RegistryMove();
        move.setStatus(RegistryMove.MOVING);
        moving.setMove(move);
        when(cache.all()).thenReturn(Arrays.asList(tenant("4-A", "ACTIVE", "n1", "x"), tenant("4-R", "READ_ONLY", "n1", "x"),
                tenant("4-S", "SUSPENDED", "n1", "x"), tenant("4-N", "ACTIVE", null, null), moving));

        // Act + Assert
        assertThat(routing.usableKeys()).containsExactly("4-A", "4-R");
    }

    @Test
    void shouldPickOneTenantPerDatabaseSkippingMovingTenants() {
        // Arrange
        RegistryTenant moving = tenant("4-M", "ACTIVE", "n1", "shared");
        RegistryMove move = new RegistryMove();
        move.setStatus(RegistryMove.MOVING);
        moving.setMove(move);
        when(cache.all()).thenReturn(Arrays.asList(moving, tenant("4-A", "ACTIVE", "n1", "shared"),
                tenant("4-B", "ACTIVE", "n1", "shared"), tenant("4-D", "ACTIVE", "n2", "ded"), tenant("4-S", "SUSPENDED", "n3", "off")));

        // Act
        Map<String, String> databases = new java.util.LinkedHashMap<>();
        routing.databases().forEach((pool, tenant) -> databases.put(pool, tenant.getTenantKey()));
        List<String> sameDatabase = new ArrayList<>();
        routing.sameDatabase(routing.all().get(1)).forEach(t -> sameDatabase.add(t.getTenantKey()));

        // Assert
        assertThat(databases).containsExactly(Map.entry("n1/shared", "4-A"), Map.entry("n2/ded", "4-D"));
        assertThat(sameDatabase).containsExactly("4-M", "4-A", "4-B");
    }

    @Test
    void shouldOpenDatabaseByRegistryKeyWhenAppWorksPerDatabase() {
        // Arrange
        when(cache.all()).thenReturn(Arrays.asList(tenant("4-A", "ACTIVE", "n1", "shared"), tenant("4-B", "SUSPENDED", "n1", "shared"),
                tenant("4-D", "ACTIVE", "n2", "ded"), tenant("4-N", "ACTIVE", null, null)));

        // Act
        DataSource shared = routing.databaseDataSource("shared");

        // Assert
        assertThat(routing.databaseKeys().keySet()).containsExactly("shared", "ded");
        assertThat(shared).isNotNull();
        assertThat(opened).containsExactly("n1/shared");
        assertThat(catchThrowableOfType(() -> routing.databaseDataSource("nope"), TenantDatabaseException.class).getStatus()).isEqualTo(404);
    }

    @Test
    void shouldCloseOldPoolWhenNoTenantUsesItAfterMove() {
        // Arrange
        RegistryTenant before = tenant("4-A", "ACTIVE", "n1-shared", "csa_shared");
        RegistryTenant after = tenant("4-A", "ACTIVE", "n2-dedicated", "csa_4_a");
        when(cache.find("4-A")).thenReturn(Optional.of(before));
        routing.dataSource("4-A");
        when(cache.all()).thenReturn(Arrays.asList(after));

        // Act
        listener.onChange(before, after);

        // Assert
        assertThat(closed).containsExactly("n1-shared");
        assertThat(pools.keys()).isEmpty();
    }

    @Test
    void shouldPutFreshTenantInCacheWhenEvicted() {
        // Arrange
        RegistryTenant fresh = tenant("4-A", "ACTIVE", "n2", "csa_4_a");
        when(client.tenant("4-A")).thenReturn(Optional.of(fresh));

        // Act
        Optional<RoutedTenant> routed = routing.evict("4-A");

        // Assert
        verify(cache).put(fresh);
        assertThat(routed.get().getPlacement().poolKey()).isEqualTo("n2/csa_4_a");
    }
}
