package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.move.TenantMoveService;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantResult;
import com.onevour.core.oniv.tenant.provisioning.payload.TenantStatusResult;
import com.onevour.core.registry.model.RegistryTenant;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ProvisioningControllerTest {

    private static final String KEY = "0123456789abcdef0123";

    private final TenantProvisioningService service = mock(TenantProvisioningService.class);
    private final TenantMoveService moves = mock(TenantMoveService.class);
    private final TenantPurgeService purges = mock(TenantPurgeService.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(
            new ProvisioningController(new ProvisioningKeyGuard(KEY), service, moves, purges)).build();

    @Test
    void shouldCreateTenantWithSnakeCaseBodyWhenKeyIsRight() throws Exception {
        // Arrange
        ProvisionTenantResult result = new ProvisionTenantResult();
        result.setExternalId("4-JTS0011");
        when(service.create(any(ProvisionTenantRequest.class))).thenReturn(result);

        // Act + Assert
        mvc.perform(post("/api/internal/provisioning/tenants").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"tenant_id\":\"oniv-1\",\"company_code\":\"4\",\"database\":{\"key\":\"n1\"},\"time_zone\":\"Asia/Jakarta\",\"brand_new\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.external_id").value("4-JTS0011"));
        verify(service).create(org.mockito.ArgumentMatchers.argThat(r -> "oniv-1".equals(r.getTenantId())
                && "Asia/Jakarta".equals(r.getTimeZone()) && r.getExtras().containsKey("brand_new")));
    }

    @Test
    void shouldServeExportPartWithRangeForResumeAndLinkOnlyWhenStorageHasOne(@org.junit.jupiter.api.io.TempDir java.nio.file.Path folder)
            throws Exception {
        // Arrange: part 2 (100 byte) di folder lokal
        com.onevour.core.oniv.tenant.export.TenantExportService exports = mock(com.onevour.core.oniv.tenant.export.TenantExportService.class);
        com.onevour.core.oniv.tenant.export.LocalExportStorage storage = new com.onevour.core.oniv.tenant.export.LocalExportStorage(folder);
        byte[] bytes = new byte[100];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) i;
        try (java.io.OutputStream out = storage.create("exports/HR/7/exp-7-000001.part2.zip")) {
            out.write(bytes);
        }
        when(exports.partKey("7", "exp-7-000001", 2)).thenReturn("exports/HR/7/exp-7-000001.part2.zip");
        when(exports.storage()).thenReturn(storage);
        when(exports.link(any(), any(), org.mockito.ArgumentMatchers.anyInt(), any(), any())).thenReturn(java.util.Optional.empty());
        MockMvc withExports = MockMvcBuilders.standaloneSetup(new ProvisioningController(new ProvisioningKeyGuard(KEY), service, moves, purges,
                null, null, exports)).build();

        // Act + Assert: unduhan lanjut dari byte 60 (206), langsung (bukan async, tidak terpotong timeout 30 detik)
        org.springframework.test.web.servlet.MvcResult part = withExports.perform(get("/api/internal/provisioning/tenants/7/exports/exp-7-000001/file")
                        .param("part", "2").header(ProvisioningKeyGuard.HEADER, KEY).header("Range", "bytes=60-"))
                .andExpect(status().isPartialContent())
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Content-Range", "bytes 60-99/100"))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.header().string("Content-Disposition",
                        "attachment; filename=\"7-exp-7-000001.part2.zip\""))
                .andReturn();
        org.assertj.core.api.Assertions.assertThat(part.getRequest().isAsyncStarted()).isFalse();
        org.assertj.core.api.Assertions.assertThat(part.getResponse().getContentAsByteArray()).isEqualTo(java.util.Arrays.copyOfRange(bytes, 60, 100));

        // ** folder lokal tidak punya tautan langsung: 404 NOT_IMPLEMENTED, oniv memakai .../file
        withExports.perform(get("/api/internal/provisioning/tenants/7/exports/exp-7-000001/link").param("part", "2")
                        .header(ProvisioningKeyGuard.HEADER, KEY))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value(NotSupportedException.ERROR));
    }

    @Test
    void shouldRefuseWrongKey() throws Exception {
        mvc.perform(post("/api/internal/provisioning/tenants/4-A/resume").header(ProvisioningKeyGuard.HEADER, "wrong"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value(403));
    }

    @Test
    void shouldPassTheSiteOfTheUserWhenOnivSendsOne() throws Exception {
        for (String action : new String[]{"deactivate", "activate"}) {
            mvc.perform(post("/api/internal/provisioning/tenants/4/users/acc-1/" + action).header(ProvisioningKeyGuard.HEADER, KEY)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"site_id\":\"BDG\"}")).andExpect(status().isNoContent());
        }

        verify(service).userActive("4", "acc-1", "BDG", false);
        verify(service).userActive("4", "acc-1", "BDG", true);
    }

    @Test
    void shouldCoverTheWholeTenantWhenOnivSendsNoSite() throws Exception {
        mvc.perform(post("/api/internal/provisioning/tenants/4/users/acc-1/deactivate").header(ProvisioningKeyGuard.HEADER, KEY))
                .andExpect(status().isNoContent());
        mvc.perform(post("/api/internal/provisioning/tenants/4/users/acc-1/activate").header(ProvisioningKeyGuard.HEADER, KEY)
                .contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isNoContent());

        verify(service).userActive("4", "acc-1", null, false);
        verify(service).userActive("4", "acc-1", null, true);
    }

    @Test
    void shouldCoverTheWholeTenantWhenOldOnivPostsNoBodyWithAnyContentType() throws Exception {
        // oniv lama: RestTemplate tanpa body, HttpURLConnection mengisi Content-Type form
        MediaType[] types = {MediaType.APPLICATION_FORM_URLENCODED, null, MediaType.APPLICATION_JSON, MediaType.TEXT_PLAIN};
        for (String action : new String[]{"deactivate", "activate"}) {
            for (MediaType type : types) {
                org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request =
                        post("/api/internal/provisioning/tenants/4/users/acc-1/" + action).header(ProvisioningKeyGuard.HEADER, KEY);
                if (type != null) request.contentType(type);
                mvc.perform(request).andExpect(status().isNoContent());
            }
        }

        verify(service, org.mockito.Mockito.times(4)).userActive("4", "acc-1", null, false);
        verify(service, org.mockito.Mockito.times(4)).userActive("4", "acc-1", null, true);
    }

    @Test
    void shouldRefuseBrokenBodyInsteadOfCoveringTheWholeTenant() throws Exception {
        for (String action : new String[]{"deactivate", "activate"}) {
            mvc.perform(post("/api/internal/provisioning/tenants/4/users/acc-1/" + action).header(ProvisioningKeyGuard.HEADER, KEY)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"site_id\":"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value(400));
        }

        org.mockito.Mockito.verifyNoInteractions(service);
    }

    @Test
    void shouldIgnoreFieldsItDoesNotKnow() throws Exception {
        mvc.perform(post("/api/internal/provisioning/tenants/4/users/acc-1/deactivate").header(ProvisioningKeyGuard.HEADER, KEY)
                .contentType(MediaType.APPLICATION_JSON).content("{\"site_id\":\"BDG\",\"baru\":1}")).andExpect(status().isNoContent());

        verify(service).userActive("4", "acc-1", "BDG", false);
    }

    @Test
    void shouldAnswer404NotImplementedWhenAppDoesNotSupportFeature() throws Exception {
        // Arrange
        doThrow(new NotSupportedException("users")).when(service).userActive("4-A", "acc-1", null, false);

        // Act + Assert
        mvc.perform(post("/api/internal/provisioning/tenants/4-A/users/acc-1/deactivate").header(ProvisioningKeyGuard.HEADER, KEY))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404))
                .andExpect(jsonPath("$.error").value(NotSupportedException.ERROR))
                .andExpect(jsonPath("$.message").value("users not implemented di aplikasi ini"));
    }

    @Test
    void shouldPurgeTenantByTenantKeyWithOnivIdInBody() throws Exception {
        // Arrange
        com.onevour.core.oniv.tenant.provisioning.payload.ProvisionPurgeResult result =
                new com.onevour.core.oniv.tenant.provisioning.payload.ProvisionPurgeResult();
        result.setTenantKey("S001");
        result.setStatus("PURGED");
        result.setRows(68);
        when(purges.purge(org.mockito.ArgumentMatchers.eq("S001"), any())).thenReturn(result);

        // Act + Assert
        mvc.perform(post("/api/internal/provisioning/tenants/S001/purge").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"oniv_tenant_id\":\"01M9SWEEK98DV3SVT9CEW8FTHT\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tenant_key").value("S001"))
                .andExpect(jsonPath("$.status").value("PURGED"))
                .andExpect(jsonPath("$.rows").value(68));
        verify(purges).purge(org.mockito.ArgumentMatchers.eq("S001"),
                org.mockito.ArgumentMatchers.argThat(r -> "01M9SWEEK98DV3SVT9CEW8FTHT".equals(r.getOnivTenantId())));
    }

    @Test
    void shouldReportMoveStatusBeforeRegistry() throws Exception {
        // Arrange
        RegistryTenant registry = new RegistryTenant();
        registry.setTenantKey("4-A");
        when(service.require("oniv-1")).thenReturn(new RoutedTenant(registry, null));
        TenantStatusResult moving = new TenantStatusResult();
        moving.setDbKey("csa_4_a");
        moving.setMoveStatus("DONE");
        when(moves.status("4-A")).thenReturn(Optional.of(moving));

        // Act + Assert
        mvc.perform(get("/api/internal/provisioning/tenants/oniv-1").header(ProvisioningKeyGuard.HEADER, KEY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.db_key").value("csa_4_a"))
                .andExpect(jsonPath("$.move_status").value("DONE"));
    }

    @Test
    void shouldAcceptMoveAndAnswerCodes() throws Exception {
        // Arrange
        RegistryTenant registry = new RegistryTenant();
        registry.setTenantKey("4-A");
        RoutedTenant tenant = new RoutedTenant(registry, null);
        when(service.require("4-A")).thenReturn(tenant);
        when(service.codes(eq("4-A"), any())).thenReturn("JTS0011");

        // Act + Assert
        mvc.perform(post("/api/internal/provisioning/tenants/4-A/move").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"database\":{\"key\":\"n2\",\"name\":\"x\"}}"))
                .andExpect(status().isAccepted());
        verify(moves).move(eq(tenant), any(), eq(false), eq(false));
        mvc.perform(put("/api/internal/provisioning/tenants/4-A/codes").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"company_code\":\"4\",\"site_code\":\"JTS0011\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.site_id").value("JTS0011"));
    }

    @Test
    void shouldStartOnlineMoveAndAcceptCutover() throws Exception {
        // Arrange
        RegistryTenant registry = new RegistryTenant();
        registry.setTenantKey("4-A");
        RoutedTenant tenant = new RoutedTenant(registry, null);
        when(service.require("4-A")).thenReturn(tenant);

        // Act + Assert
        mvc.perform(post("/api/internal/provisioning/tenants/4-A/move").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"database\":{\"key\":\"n2\",\"name\":\"x\"},\"online\":true}"))
                .andExpect(status().isAccepted());
        verify(moves).move(eq(tenant), any(), eq(true), eq(false));
        mvc.perform(post("/api/internal/provisioning/tenants/4-A/move/cutover").header(ProvisioningKeyGuard.HEADER, KEY))
                .andExpect(status().isAccepted());
        verify(moves).cutover(tenant);
        mvc.perform(post("/api/internal/provisioning/tenants/4-A/move/cutover").header(ProvisioningKeyGuard.HEADER, "salah"))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void shouldAnswer409OnlineMoveNotSuitableWithTablesAndEstimate() throws Exception {
        // Arrange
        RoutedTenant tenant = new RoutedTenant(new RegistryTenant(), null);
        when(service.require("4-A")).thenReturn(tenant);
        com.onevour.core.oniv.tenant.move.FullCopyEstimate estimate = com.onevour.core.oniv.tenant.move.FullCopyEstimate.of(
                java.util.Arrays.asList(new com.onevour.core.oniv.tenant.move.TenantRows.FullCopy("gl_note", "NO_PRIMARY_KEY", 150_000),
                        new com.onevour.core.oniv.tenant.move.TenantRows.FullCopy("tax", "NOT_CAPTURED", 20)),
                new com.onevour.core.oniv.tenant.move.MoveLimits());
        doThrow(new com.onevour.core.oniv.tenant.move.OnlineMoveNotSuitableException(estimate))
                .when(moves).move(eq(tenant), any(), eq(true), eq(false));

        // Act + Assert
        mvc.perform(post("/api/internal/provisioning/tenants/4-A/move").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"database\":{\"key\":\"n2\",\"name\":\"erp_4_a\"},\"online\":true}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("ONLINE_MOVE_NOT_SUITABLE"))
                .andExpect(jsonPath("$.full_copy_tables[0].table").value("gl_note"))
                .andExpect(jsonPath("$.full_copy_tables[0].rows").value(150_000))
                .andExpect(jsonPath("$.full_copy_tables[0].over_limit").value(true))
                .andExpect(jsonPath("$.full_copy_tables[1].over_limit").value(false))
                .andExpect(jsonPath("$.full_copy_rows").value(150_020))
                .andExpect(jsonPath("$.cutover_estimate_seconds").value(16))
                .andExpect(jsonPath("$.full_copy_max_rows").value(100_000))
                .andExpect(jsonPath("$.cutover_target_seconds").value(300));
    }

    @Test
    void shouldPassTlsRequiredToMove() throws Exception {
        // Arrange
        RoutedTenant tenant = new RoutedTenant(new RegistryTenant(), null);
        when(service.require("4-A")).thenReturn(tenant);

        // Act
        mvc.perform(post("/api/internal/provisioning/tenants/4-A/move").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"database\":{\"key\":\"n2\",\"name\":\"x\"},\"online\":true,\"tls_required\":true}"))
                .andExpect(status().isAccepted());

        // Assert
        verify(moves).move(eq(tenant), any(), eq(true), eq(true));
    }

    @Test
    void shouldAnswer422WithTlsErrorCodeWhenTlsMoveIsRefused() throws Exception {
        // Arrange
        RoutedTenant tenant = new RoutedTenant(new RegistryTenant(), null);
        when(service.require("4-A")).thenReturn(tenant);
        doThrow(new com.onevour.core.oniv.tenant.MoveTlsException(com.onevour.core.oniv.tenant.MoveTlsException.REQUIRED,
                "server DB asal n1/csa_shared tidak menerima TLS", null)).when(moves).move(eq(tenant), any(), eq(false), eq(true));

        // Act + Assert
        mvc.perform(post("/api/internal/provisioning/tenants/4-A/move").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"database\":{\"key\":\"n2\",\"name\":\"x\"},\"tls_required\":true}"))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.error").value("MOVE_TLS_REQUIRED"))
                .andExpect(jsonPath("$.message").value("MOVE_TLS_REQUIRED: server DB asal n1/csa_shared tidak menerima TLS"));
    }

    @Test
    void shouldPassSiteModulesAndLimitsToService() throws Exception {
        // Act + Assert
        mvc.perform(put("/api/internal/provisioning/tenants/4/sites/S001/modules").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"modules\":[\"HR_PAYROLL\"]}"))
                .andExpect(status().isNoContent());
        mvc.perform(put("/api/internal/provisioning/tenants/4/sites/S001/limits").header(ProvisioningKeyGuard.HEADER, KEY)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"max_users\":10,\"max_sites\":null}"))
                .andExpect(status().isNoContent());
        verify(service).siteModules("4", "S001", java.util.Collections.singleton("HR_PAYROLL"));
        verify(service).siteLimits(eq("4"), eq("S001"), org.mockito.ArgumentMatchers.argThat(m -> Integer.valueOf(10).equals(m.get("max_users"))));
    }
}
