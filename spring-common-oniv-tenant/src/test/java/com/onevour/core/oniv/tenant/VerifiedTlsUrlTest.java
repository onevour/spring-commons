package com.onevour.core.oniv.tenant;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** URL JDBC pindah DB: tls_required = TLS terverifikasi (pool terpisah), tanpa tls_required = URL 2.6.0 */
class VerifiedTlsUrlTest {

    private static final String CA = "/etc/oniv/db-ca.pem";

    private final DatabasePlacement erp = new DatabasePlacement("pg-sgp", "erp_4_a", Engine.POSTGRESQL, "pg.sgp", 5432, null);
    private final DatabasePlacement csa = new DatabasePlacement("ma-sgp", "csa_4_a", Engine.MARIADB, "ma.sgp", 3306, null);

    private static String url(TenantPools pools, boolean verified, DatabasePlacement placement) {
        return ((HikariDataSource) (verified ? pools.getVerified(placement) : pools.get(placement))).getJdbcUrl();
    }

    private static TenantPools pools(Engine engine, String caPath) {
        NodeCatalog catalog = new NodeCatalog(engine, NodeCredentials.local("app", "secret"));
        catalog.setTls(DatabaseTls.of(caPath));
        return new TenantPools(catalog);
    }

    @Test
    void shouldUseVerifyFullWithConfiguredCaWhenPostgresMoveRequiresTls() {
        // Arrange
        try (TenantPools pools = pools(Engine.POSTGRESQL, CA)) {

            // Act
            String url = url(pools, true, erp);

            // Assert
            assertThat(url).isEqualTo("jdbc:postgresql://pg.sgp:5432/erp_4_a?sslmode=verify-full&sslrootcert=/etc/oniv/db-ca.pem");
        }
    }

    @Test
    void shouldKeep260UrlWhenPostgresMoveIsInsideOneDataCenter() {
        // Arrange
        try (TenantPools pools = pools(Engine.POSTGRESQL, CA)) {

            // Act
            String url = url(pools, false, erp);

            // Assert
            assertThat(url).isEqualTo("jdbc:postgresql://pg.sgp:5432/erp_4_a");
        }
    }

    @Test
    void shouldUseVerifyFullWithServerCertWhenMariaDbMoveRequiresTls() {
        // Arrange
        try (TenantPools pools = pools(Engine.MARIADB, CA)) {

            // Act
            String url = url(pools, true, csa);

            // Assert
            assertThat(url).isEqualTo("jdbc:mariadb://ma.sgp:3306/csa_4_a?useUnicode=true&characterEncoding=UTF-8"
                    + "&assureReadOnly=true&sslMode=verify-full&serverSslCert=/etc/oniv/db-ca.pem");
        }
    }

    @Test
    void shouldKeep260UrlWhenMariaDbMoveIsInsideOneDataCenter() {
        // Arrange
        try (TenantPools pools = pools(Engine.MARIADB, CA)) {

            // Act
            String url = url(pools, false, csa);

            // Assert
            assertThat(url).isEqualTo("jdbc:mariadb://ma.sgp:3306/csa_4_a?useUnicode=true&characterEncoding=UTF-8&assureReadOnly=true");
        }
    }

    @Test
    void shouldStillVerifyWithDriverDefaultCaWhenCaPathIsEmpty() {
        // Arrange
        try (TenantPools postgres = pools(Engine.POSTGRESQL, " "); TenantPools mariadb = pools(Engine.MARIADB, null)) {

            // Act
            String pg = url(postgres, true, erp);
            String ma = url(mariadb, true, csa);

            // Assert
            assertThat(pg).endsWith("/erp_4_a?sslmode=verify-full");
            assertThat(ma).endsWith("&sslMode=verify-full");
        }
    }

    @Test
    void shouldKeepVerifiedPoolSeparateFromTenantPool() {
        // Arrange
        try (TenantPools pools = pools(Engine.POSTGRESQL, CA)) {

            // Act
            pools.get(erp);
            pools.getVerified(erp);

            // Assert
            assertThat(pools.keys()).containsExactlyInAnyOrder("pg-sgp/erp_4_a", "pg-sgp/erp_4_a#tls");
        }
    }

    @Test
    void shouldCloseVerifiedPoolOnRetainOnlyWhenDatabaseIsNotPinned() {
        // Arrange
        try (TenantPools pools = pools(Engine.POSTGRESQL, CA)) {
            pools.getVerified(erp);
            pools.pin(erp);

            // Act
            pools.retain(java.util.Collections.emptyList());
            boolean keptWhilePinned = pools.keys().contains("pg-sgp/erp_4_a#tls");
            pools.unpin(erp);
            pools.retain(java.util.Collections.emptyList());

            // Assert
            assertThat(keptWhilePinned).isTrue();
            assertThat(pools.keys()).isEmpty();
        }
    }

    @Test
    void shouldBuildVerifiedServerUrlForProvisioner() {
        // Arrange
        Node postgres = new Node("pg-sgp", Engine.POSTGRESQL, "pg.sgp", 5432, Tier.DEDICATED, null);
        Node mariadb = new Node("ma-sgp", Engine.MARIADB, "ma.sgp", 3306, Tier.DEDICATED, null);

        // Act
        String pg = postgres.verifiedServerUrl(DatabaseTls.of(CA));
        String ma = mariadb.verifiedServerUrl(DatabaseTls.of(CA));

        // Assert
        assertThat(pg).isEqualTo("jdbc:postgresql://pg.sgp:5432/postgres?sslmode=verify-full&sslrootcert=/etc/oniv/db-ca.pem");
        assertThat(ma).isEqualTo("jdbc:mariadb://ma.sgp:3306/?useUnicode=true&characterEncoding=UTF-8&assureReadOnly=true"
                + "&sslMode=verify-full&serverSslCert=/etc/oniv/db-ca.pem");
    }

    @Test
    void shouldRefuseCaPathThatWouldChangeJdbcUrlParameters() {
        assertThatThrownBy(() -> DatabaseTls.of("/etc/ca.pem&sslmode=disable")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DatabaseTls.of("/etc/my ca.pem")).isInstanceOf(IllegalArgumentException.class);
    }
}
