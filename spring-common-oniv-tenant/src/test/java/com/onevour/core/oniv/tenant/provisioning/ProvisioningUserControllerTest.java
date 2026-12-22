package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.Engine;
import com.onevour.core.oniv.tenant.NodeCatalog;
import com.onevour.core.oniv.tenant.NodeCredentials;
import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.TenantRouting;
import com.onevour.core.oniv.tenant.move.TenantMoveService;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionMoveUserRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUpdateUserRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUserRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionUserResult;
import com.onevour.core.registry.model.RegistryMove;
import com.onevour.core.registry.model.RegistryTenant;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.sql.DataSource;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** rute pengguna 2.6.0 (MOVE_USER, UPDATE_USER, field baru CREATE_USER) lewat controller + service sungguhan */
class ProvisioningUserControllerTest {

    private static final String KEY = "0123456789abcdef0123";
    private static final String BASE = "/api/internal/provisioning/tenants/4-A/users";
    private static final String MOVE_BODY = "{\"tenant_id\":\"01JDB\",\"site_id\":\"13\",\"site_code\":\"JKT\","
            + "\"previous_account_id\":\"acc-old\",\"previous_login\":\"t001:crb:budi\",\"account_id\":\"acc-new\","
            + "\"login\":\"t001:jkt:budi\",\"external_id\":\"MLG0041\",\"name\":\"Budi\",\"account_type\":\"MANAGED\"}";
    private static final String UPDATE_BODY = "{\"tenant_id\":\"01JDA4\",\"account_id\":\"acc-1\",\"login\":\"t001:ho:cici\","
            + "\"external_id\":\"MLG0042\",\"name\":\"Cici\"}";

    /** seeder aplikasi tanpa rute pengguna 2.6.0 */
    abstract static class Seeder implements TenantSeeder {
        @Override
        public com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantResult seed(DataSource dataSource, RoutedTenant tenant,
                com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantRequest request) {
            return null;
        }
    }

    private final TenantRouting routing = mock(TenantRouting.class);
    private final DataSource dataSource = mock(DataSource.class);

    private MockMvc mvc(TenantSeeder seeder) {
        TenantProvisioningService service = new TenantProvisioningService(routing,
                new NodeCatalog(Engine.MARIADB, NodeCredentials.local("dev", "dev")), mock(TenantDatabaseCreator.class),
                mock(TenantSchema.class), seeder);
        return MockMvcBuilders.standaloneSetup(new ProvisioningController(new ProvisioningKeyGuard(KEY), service,
                mock(TenantMoveService.class), mock(TenantPurgeService.class))).build();
    }

    private void registered(String moveStatus) {
        RegistryTenant tenant = new RegistryTenant();
        tenant.setTenantKey("4-A");
        tenant.setStatus("ACTIVE");
        if (moveStatus != null) {
            RegistryMove move = new RegistryMove();
            move.setStatus(moveStatus);
            tenant.setMove(move);
        }
        RoutedTenant routed = new RoutedTenant(tenant, null);
        when(routing.find("4-A")).thenReturn(Optional.of(routed));
        when(routing.findByOnivTenantId(anyString())).thenReturn(Optional.empty());
        when(routing.dataSource(routed)).thenReturn(dataSource);
    }

    @Test
    void shouldAnswer501WhenAppDoesNotSupportMoveOrUpdateUser() throws Exception {
        // Arrange
        registered(null);
        MockMvc mvc = mvc(new Seeder() {
        });

        // Act + Assert
        mvc.perform(post(BASE + "/acc-old/move").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(MOVE_BODY))
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.code").value(501))
                .andExpect(jsonPath("$.error").value(NotSupportedException.ERROR));
        mvc.perform(put(BASE + "/acc-1").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(UPDATE_BODY))
                .andExpect(status().isNotImplemented())
                .andExpect(jsonPath("$.error").value(NotSupportedException.ERROR));
    }

    @Test
    void shouldMoveUserWithSnakeCaseBodyAndAnswerUserId() throws Exception {
        // Arrange
        registered(null);
        AtomicReference<ProvisionMoveUserRequest> seen = new AtomicReference<>();
        AtomicReference<String> previous = new AtomicReference<>();
        MockMvc mvc = mvc(new Seeder() {
            @Override
            public ProvisionUserResult moveUser(DataSource db, RoutedTenant tenant, String previousAccountId,
                                                ProvisionMoveUserRequest request) {
                previous.set(previousAccountId);
                seen.set(request);
                ProvisionUserResult result = new ProvisionUserResult();
                result.setUserId("u-92");
                return result;
            }
        });

        // Act + Assert
        mvc.perform(post(BASE + "/acc-old/move").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(MOVE_BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.user_id").value("u-92"));
        assertThat(previous.get()).isEqualTo("acc-old");
        assertThat(seen.get().getAccountId()).isEqualTo("acc-new");
        assertThat(seen.get().getSiteCode()).isEqualTo("JKT");
        assertThat(seen.get().getPreviousLogin()).isEqualTo("t001:crb:budi");
        assertThat(seen.get().getLogin()).isEqualTo("t001:jkt:budi");
        assertThat(seen.get().getExternalId()).isEqualTo("MLG0041");
        assertThat(seen.get().getAccountType()).isEqualTo("MANAGED");
    }

    @Test
    void shouldUpdateUserAndAnswer204() throws Exception {
        // Arrange
        registered(null);
        AtomicReference<ProvisionUpdateUserRequest> seen = new AtomicReference<>();
        MockMvc mvc = mvc(new Seeder() {
            @Override
            public void updateUser(DataSource db, RoutedTenant tenant, String accountId, ProvisionUpdateUserRequest request) {
                seen.set(request);
            }
        });

        // Act + Assert
        mvc.perform(put(BASE + "/acc-1").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(UPDATE_BODY))
                .andExpect(status().isNoContent());
        assertThat(seen.get().getExternalId()).isEqualTo("MLG0042");
        assertThat(seen.get().getLogin()).isEqualTo("t001:ho:cici");
        assertThat(seen.get().getName()).isEqualTo("Cici");
    }

    @Test
    void shouldRefuseInvalidBodiesWith400() throws Exception {
        // Arrange
        registered(null);
        MockMvc mvc = mvc(new Seeder() {
        });

        // Act + Assert: tanpa account_id baru, previous_account_id beda dengan path, akun baru = lama, account_id beda
        mvc.perform(post(BASE + "/acc-old/move").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"login\":\"t001:jkt:budi\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("account_id wajib diisi"));
        mvc.perform(post(BASE + "/acc-old/move").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"account_id\":\"acc-new\",\"previous_account_id\":\"acc-x\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(BASE + "/acc-old/move").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"account_id\":\"acc-old\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(BASE + "/acc-old/move").header(ProvisioningKeyGuard.HEADER, KEY))
                .andExpect(status().isBadRequest());
        mvc.perform(put(BASE + "/acc-1").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"account_id\":\"acc-2\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("account_id body tidak sama dengan path"));
        mvc.perform(put(BASE + "/acc-1").header(ProvisioningKeyGuard.HEADER, KEY))
                .andExpect(status().isBadRequest());
    }

    @Test
    void shouldRefuseWrongKeyAndTenantBeingMoved() throws Exception {
        // Arrange: registry MOVING (maintenance) = 409 seperti rute pengguna lain
        registered(RegistryMove.MOVING);
        MockMvc mvc = mvc(new Seeder() {
        });

        // Act + Assert
        mvc.perform(post(BASE + "/acc-old/move").header(ProvisioningKeyGuard.HEADER, "salah")
                        .contentType(MediaType.APPLICATION_JSON).content(MOVE_BODY))
                .andExpect(status().isForbidden());
        mvc.perform(post(BASE + "/acc-old/move").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(MOVE_BODY))
                .andExpect(status().isConflict());
        mvc.perform(put(BASE + "/acc-1").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content(UPDATE_BODY))
                .andExpect(status().isConflict());
        mvc.perform(put(BASE + "/acc-1").header(ProvisioningKeyGuard.HEADER, "salah")
                        .contentType(MediaType.APPLICATION_JSON).content(UPDATE_BODY))
                .andExpect(status().isForbidden());
    }

    @Test
    void shouldReadNewOptionalCreateUserFieldsAndStillAcceptOldBody() throws Exception {
        // Arrange
        registered(null);
        AtomicReference<ProvisionUserRequest> seen = new AtomicReference<>();
        MockMvc mvc = mvc(new Seeder() {
            @Override
            public ProvisionUserResult createUser(DataSource db, RoutedTenant tenant, ProvisionUserRequest request) {
                seen.set(request);
                ProvisionUserResult result = new ProvisionUserResult();
                result.setUserId("u-91");
                return result;
            }
        });

        // Act + Assert
        mvc.perform(post(BASE).header(ProvisioningKeyGuard.HEADER, KEY).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenant_id\":\"01JDA4\",\"account_id\":\"acc-1\",\"login\":\"t001:ho:cici\",\"account_type\":\"MANAGED\","
                                + "\"external_id\":\"MLG0041\",\"previous_account_id\":\"acc-0\",\"previous_login\":\"t001:crb:cici\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.user_id").value("u-91"));
        assertThat(seen.get().getExternalId()).isEqualTo("MLG0041");
        assertThat(seen.get().getPreviousAccountId()).isEqualTo("acc-0");
        assertThat(seen.get().getPreviousLogin()).isEqualTo("t001:crb:cici");

        mvc.perform(post(BASE).header(ProvisioningKeyGuard.HEADER, KEY).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenant_id\":\"01JDA4\",\"account_id\":\"acc-1\",\"login\":\"a@b.c\",\"account_type\":\"PERSONAL\"}"))
                .andExpect(status().isOk());
        assertThat(seen.get().getExternalId()).isNull();
        assertThat(seen.get().getPreviousAccountId()).isNull();
    }
}
