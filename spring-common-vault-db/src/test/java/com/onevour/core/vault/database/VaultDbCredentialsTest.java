package com.onevour.core.vault.database;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.lease.event.LeaseListener;
import org.springframework.vault.core.lease.SecretLeaseContainer;
import org.springframework.vault.core.lease.domain.Lease;
import org.springframework.vault.core.lease.domain.RequestedSecret;
import org.springframework.vault.core.lease.event.SecretLeaseCreatedEvent;
import org.springframework.vault.support.VaultResponse;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class VaultDbCredentialsTest {

    private static final String STATIC_ROLE = "sds-dashboard-api";

    private static final String DYNAMIC_ROLE = "sds-absence-api-node2";

    private VaultOperations vault;

    private SecretLeaseContainer leases;

    private ScheduledExecutorService scheduler;

    private VaultDbCredentials credentials;

    private LeaseListener leaseListener;

    private final List<RequestedSecret> requested = new ArrayList<>();

    @BeforeEach
    void setUp() {
        vault = mock(VaultOperations.class);
        leases = mock(SecretLeaseContainer.class);
        scheduler = mock(ScheduledExecutorService.class);
        doReturn(mock(ScheduledFuture.class)).when(scheduler).schedule(any(Runnable.class), anyLong(), any(TimeUnit.class));
        doAnswer(call -> leaseListener = call.getArgument(0)).when(leases).addLeaseListener(any());
        // ** container langsung memberi lease pertama saat secret diminta
        doAnswer(call -> {
            RequestedSecret secret = call.getArgument(0);
            requested.add(secret);
            leaseListener.onLeaseEvent(created(secret, "v-approle-1", "dyn-1"));
            return null;
        }).when(leases).addRequestedSecret(any());
        credentials = new VaultDbCredentials(vault, leases, "database",
                role -> DYNAMIC_ROLE.equals(role) ? CredentialMode.DYNAMIC : CredentialMode.STATIC,
                Duration.ofMinutes(1), Duration.ofSeconds(2), Duration.ofSeconds(1), scheduler);
    }

    // ---------- STATIC ----------

    @Test
    void staticBindSetsFixedUserOnPoolBeforeStart() {
        staticReturns("sds_dashboard_app", "pw-1", 3600);
        HikariDataSource pool = new HikariDataSource();

        credentials.bind(STATIC_ROLE, pool);

        assertThat(pool.getUsername()).isEqualTo("sds_dashboard_app");
        assertThat(pool.getPassword()).isEqualTo("pw-1");
        verify(leases, never()).addRequestedSecret(any());
    }

    @Test
    void staticRotationPutsNewPasswordOnAllBoundPoolsAndListeners() {
        staticReturns("sds_dashboard_app", "pw-1", 3600);
        HikariDataSource first = new HikariDataSource();
        HikariDataSource second = new HikariDataSource();
        List<String> heard = new ArrayList<>();
        credentials.bind(STATIC_ROLE, first);
        credentials.bind(STATIC_ROLE, second);
        credentials.addListener(STATIC_ROLE, credential -> heard.add(credential.getPassword()));

        staticReturns("sds_dashboard_app", "pw-2", 86400);
        credentials.refresh(STATIC_ROLE);

        assertThat(first.getPassword()).isEqualTo("pw-2");
        assertThat(second.getPassword()).isEqualTo("pw-2");
        assertThat(heard).containsExactly("pw-2");
    }

    @Test
    void staticSamePasswordDoesNotNotify() {
        staticReturns("sds_dashboard_app", "pw-1", 3600);
        List<String> heard = new ArrayList<>();
        credentials.credential(STATIC_ROLE);
        credentials.addListener(STATIC_ROLE, credential -> heard.add(credential.getPassword()));

        credentials.refresh(STATIC_ROLE);

        assertThat(heard).isEmpty();
    }

    @Test
    void unboundPoolKeepsOldPassword() {
        staticReturns("sds_dashboard_app", "pw-1", 3600);
        HikariDataSource pool = new HikariDataSource();
        credentials.bind(STATIC_ROLE, pool);
        credentials.unbind(STATIC_ROLE, pool);

        staticReturns("sds_dashboard_app", "pw-2", 3600);
        credentials.refresh(STATIC_ROLE);

        assertThat(pool.getPassword()).isEqualTo("pw-1");
    }

    @Test
    void staticNextReadIsScheduledJustAfterVaultRotates() {
        staticReturns("sds_dashboard_app", "pw-1", 120);

        credentials.credential(STATIC_ROLE);

        ArgumentCaptor<Long> delay = ArgumentCaptor.forClass(Long.class);
        verify(scheduler).schedule(any(Runnable.class), delay.capture(), eq(TimeUnit.MILLISECONDS));
        assertThat(delay.getValue()).isEqualTo(122_000L);
        verify(scheduler).scheduleWithFixedDelay(any(Runnable.class), eq(60_000L), eq(60_000L), eq(TimeUnit.MILLISECONDS));
    }

    @Test
    void staticZeroTtlIsRetriedAfterMinimumDelay() {
        staticReturns("sds_dashboard_app", "pw-1", 0);

        credentials.credential(STATIC_ROLE);

        verify(scheduler).schedule(any(Runnable.class), eq(StaticRoleSource.MIN_DELAY.toMillis()), eq(TimeUnit.MILLISECONDS));
    }

    @Test
    void staticCredentialIsCached() {
        staticReturns("sds_dashboard_app", "pw-1", 3600);

        credentials.credential(STATIC_ROLE);
        credentials.credential(STATIC_ROLE);

        verify(vault, times(1)).read("database/static-creds/" + STATIC_ROLE);
    }

    @Test
    void staticMissingSecretFailsFast() {
        when(vault.read("database/static-creds/" + STATIC_ROLE)).thenReturn(null);

        assertThatThrownBy(() -> credentials.credential(STATIC_ROLE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("database/static-creds/" + STATIC_ROLE);
    }

    @Test
    void staticOneTimeReadsWithoutRevoke() {
        staticReturns("hr_provisioner", "pw-p", 3600, "sds-absence-api-provisioner");

        try (OneTimeCredential once = credentials.oneTime("sds-absence-api-provisioner")) {
            assertThat(once.getCredential().getUsername()).isEqualTo("hr_provisioner");
        }

        verify(vault, never()).write(eq("sys/leases/revoke"), any());
    }

    // ---------- DYNAMIC ----------

    @Test
    void dynamicBindRequestsRotatingLease() {
        HikariDataSource pool = new HikariDataSource();

        credentials.bind(DYNAMIC_ROLE, pool);

        assertThat(requested).hasSize(1);
        assertThat(requested.get(0).getPath()).isEqualTo("database/creds/" + DYNAMIC_ROLE);
        assertThat(requested.get(0).getMode()).isEqualTo(RequestedSecret.Mode.ROTATE);
        assertThat(pool.getUsername()).isEqualTo("v-approle-1");
        verify(vault, never()).read(any());
    }

    @Test
    void dynamicNewLeaseReplacesUserOnPools() {
        HikariDataSource pool = new HikariDataSource();
        List<String> heard = new ArrayList<>();
        credentials.bind(DYNAMIC_ROLE, pool);
        credentials.addListener(DYNAMIC_ROLE, credential -> heard.add(credential.getUsername()));

        leaseListener.onLeaseEvent(created(requested.get(0), "v-approle-2", "dyn-2"));

        assertThat(pool.getUsername()).isEqualTo("v-approle-2");
        assertThat(pool.getPassword()).isEqualTo("dyn-2");
        assertThat(heard).containsExactly("v-approle-2");
    }

    @Test
    void dynamicIgnoresLeasesItDidNotRequest() {
        HikariDataSource pool = new HikariDataSource();
        credentials.bind(DYNAMIC_ROLE, pool);

        leaseListener.onLeaseEvent(created(RequestedSecret.rotating("database/creds/other"), "v-other", "x"));

        assertThat(pool.getUsername()).isEqualTo("v-approle-1");
    }

    @Test
    void dynamicOneTimeRevokesLeaseOnClose() {
        VaultResponse response = response("v-prov-1", "p", null);
        response.setLeaseId("database/creds/prov/abc");
        response.setLeaseDuration(3600);
        when(vault.read("database/creds/" + DYNAMIC_ROLE)).thenReturn(response);

        try (OneTimeCredential once = credentials.oneTime(DYNAMIC_ROLE)) {
            assertThat(once.getCredential().getUsername()).isEqualTo("v-prov-1");
        }

        verify(vault).write("sys/leases/revoke", Map.of("lease_id", "database/creds/prov/abc"));
    }

    @Test
    void dynamicWithoutLeaseContainerFailsClearly() {
        VaultDbCredentials noLeases = new VaultDbCredentials(vault, null, "database", role -> CredentialMode.DYNAMIC,
                Duration.ZERO, Duration.ZERO, Duration.ofSeconds(1), scheduler);

        assertThatThrownBy(() -> noLeases.credential(DYNAMIC_ROLE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("SecretLeaseContainer");
    }

    @Test
    void toStringNeverShowsPassword() {
        assertThat(new DbCredential("u", "secret-pw", Duration.ofSeconds(5)).toString()).doesNotContain("secret-pw");
    }

    // ---------- helper ----------

    private void staticReturns(String username, String password, int ttl) {
        staticReturns(username, password, ttl, STATIC_ROLE);
    }

    private void staticReturns(String username, String password, int ttl, String role) {
        when(vault.read("database/static-creds/" + role)).thenReturn(response(username, password, ttl));
    }

    private static VaultResponse response(String username, String password, Integer ttl) {
        Map<String, Object> data = new HashMap<>();
        data.put("username", username);
        data.put("password", password);
        if (ttl != null) data.put("ttl", ttl);
        VaultResponse response = new VaultResponse();
        response.setData(data);
        return response;
    }

    private static SecretLeaseCreatedEvent created(RequestedSecret secret, String username, String password) {
        Map<String, Object> data = new HashMap<>();
        data.put("username", username);
        data.put("password", password);
        return new SecretLeaseCreatedEvent(secret, Lease.of("lease-" + username, Duration.ofHours(24), true), data);
    }
}
