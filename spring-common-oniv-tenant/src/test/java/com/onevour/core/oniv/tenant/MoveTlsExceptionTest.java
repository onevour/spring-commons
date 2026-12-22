package com.onevour.core.oniv.tenant;

import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLHandshakeException;
import java.sql.SQLException;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class MoveTlsExceptionTest {

    @Test
    void shouldReportTlsRequiredWhenPostgresServerHasNoSsl() {
        // Act
        Optional<MoveTlsException> e = MoveTlsException.classify(new SQLException("The server does not support SSL.", "08004"),
                "asal pg-1/erp_4_a");

        // Assert
        assertThat(e).isPresent();
        assertThat(e.get().getError()).isEqualTo(MoveTlsException.REQUIRED);
        assertThat(e.get().getStatus()).isEqualTo(422);
        assertThat(e.get().getMessage()).startsWith("MOVE_TLS_REQUIRED: server DB asal pg-1/erp_4_a tidak menerima TLS")
                .contains("tanpa koneksi plaintext");
    }

    @Test
    void shouldReportTlsRequiredWhenMariaDbServerHasNoSslInsidePoolError() {
        // Arrange: Hikari membungkus kesalahan driver
        RuntimeException pool = new RuntimeException("Failed to initialize pool",
                new SQLException("Trying to connect with ssl, but ssl not enabled in the server"));

        // Act
        Optional<MoveTlsException> e = MoveTlsException.classify(pool, "tujuan ma-sgp/csa_4_a");

        // Assert
        assertThat(e.map(MoveTlsException::getError)).contains(MoveTlsException.REQUIRED);
    }

    @Test
    void shouldReportTlsFailedWhenCertificateIsNotTrusted() {
        // Arrange
        SQLException driver = new SQLException("SSL error: PKIX path building failed",
                new SSLHandshakeException("PKIX path building failed: unable to find valid certification path"));

        // Act
        Optional<MoveTlsException> e = MoveTlsException.classify(driver, "tujuan pg-sgp/erp_4_a");

        // Assert
        assertThat(e.map(MoveTlsException::getError)).contains(MoveTlsException.FAILED);
        assertThat(e.get().getMessage()).startsWith("MOVE_TLS_FAILED: verifikasi TLS server DB tujuan pg-sgp/erp_4_a gagal")
                .contains("app.database.tls.ca-path");
    }

    @Test
    void shouldReportTlsFailedWhenHostnameDoesNotMatchCertificate() {
        // Act
        Optional<MoveTlsException> e = MoveTlsException.classify(new SQLException(
                "The hostname pg.sgp could not be verified by hostnameverifier PgjdbcHostnameVerifier."), "tujuan pg-sgp/erp_4_a");

        // Assert
        assertThat(e.map(MoveTlsException::getError)).contains(MoveTlsException.FAILED);
    }

    @Test
    void shouldLeaveNonTlsFailureAsIs() {
        // Act
        Optional<MoveTlsException> e = MoveTlsException.classify(new SQLException("password authentication failed for user \"x\""),
                "asal pg-1/erp_4_a");

        // Assert
        assertThat(e).isEmpty();
    }
}
