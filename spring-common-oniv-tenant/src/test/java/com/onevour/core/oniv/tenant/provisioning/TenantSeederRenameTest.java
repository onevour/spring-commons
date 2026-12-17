package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionSiteRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantRequest;
import com.onevour.core.oniv.tenant.provisioning.payload.ProvisionTenantResult;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** UPDATE_SITE: nama site dan perusahaan dari oniv dirapikan library, aplikasi cukup menulis ke tabelnya. */
class TenantSeederRenameTest {

    @Test
    void shouldPassTrimmedNamesToRenameSite() {
        List<String> calls = new ArrayList<>();
        TenantSeeder seeder = new Renaming(calls);

        seeder.updateSite(null, null, "S00101", request("  SANITAS PUSAT ", " "));

        assertThat(calls).containsExactly("S00101|SANITAS PUSAT|null");
    }

    @Test
    void shouldDoNothingWhenOnivSendsNoName() {
        List<String> calls = new ArrayList<>();

        new Renaming(calls).updateSite(null, null, "S00101", request(null, ""));
        new Renaming(calls).updateSite(null, null, "S00101", null);

        assertThat(calls).isEmpty();
    }

    @Test
    void shouldAnswerNotImplementedWhenAppDoesNotRenameSites() {
        TenantSeeder seeder = (dataSource, tenant, request) -> new ProvisionTenantResult();

        Throwable thrown = catchThrowable(() -> seeder.updateSite(null, null, "S00101", request("SANITAS", "PT")));

        assertThat(thrown).isInstanceOf(NotSupportedException.class);
        assertThat(((NotSupportedException) thrown).getStatus()).isEqualTo(404);
    }

    private static ProvisionSiteRequest request(String siteName, String name) {
        ProvisionSiteRequest request = new ProvisionSiteRequest();
        request.setSiteName(siteName);
        request.setName(name);
        return request;
    }

    static class Renaming implements TenantSeeder {
        final List<String> calls;

        Renaming(List<String> calls) {
            this.calls = calls;
        }

        @Override
        public ProvisionTenantResult seed(DataSource dataSource, RoutedTenant tenant, ProvisionTenantRequest request) {
            return new ProvisionTenantResult();
        }

        @Override
        public void renameSite(DataSource dataSource, RoutedTenant tenant, String siteId, String siteName, String companyName) {
            calls.add(siteId + "|" + siteName + "|" + companyName);
        }
    }
}
