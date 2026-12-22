package com.onevour.core.oniv.tenant;

import javax.net.ssl.SSLException;
import java.security.GeneralSecurityException;
import java.util.Locale;
import java.util.Optional;

/**
 * 422 pindah DB tls_required (2.6.1) gagal karena TLS; tidak pernah dicoba lagi tanpa TLS. Pesan diawali kode supaya
 * kode ikut terbaca di {@code move_error} GET status (pindah di latar) dan di body error (cek awal sinkron):
 * <ul>
 * <li>{@value #REQUIRED}: server DB tidak menawarkan TLS (PostgreSQL tanpa ssl, MariaDB tanpa have_ssl);</li>
 * <li>{@value #FAILED}: TLS ada tetapi verifikasi gagal (CA tidak dipercaya, nama host tidak cocok, file CA tidak
 * terbaca, handshake gagal).</li>
 * </ul>
 */
public class MoveTlsException extends TenantDatabaseException {

    public static final String REQUIRED = "MOVE_TLS_REQUIRED";

    public static final String FAILED = "MOVE_TLS_FAILED";

    private final String error;

    public MoveTlsException(String error, String message, Throwable cause) {
        super(422, error + ": " + message, cause);
        this.error = error;
    }

    public String getError() {
        return error;
    }

    /**
     * kesalahan koneksi TLS terverifikasi sebagai {@link MoveTlsException}; kosong bila penyebabnya bukan TLS (mis.
     * password, jaringan), yang tetap dilaporkan apa adanya
     *
     * @param where server yang dihubungi, mis. "asal n1-shared/csa_shared"
     */
    public static Optional<MoveTlsException> classify(Throwable failure, String where) {
        for (Throwable each = failure; each != null; each = each.getCause() == each ? null : each.getCause()) {
            if (each instanceof MoveTlsException) return Optional.of((MoveTlsException) each);
            String text = String.valueOf(each.getMessage()).toLowerCase(Locale.ROOT);
            // ** PostgreSQL "The server does not support SSL.", MariaDB "ssl not enabled in the server"
            if (text.contains("does not support ssl") || text.contains("ssl not enabled")) {
                return Optional.of(new MoveTlsException(REQUIRED, "server DB " + where + " tidak menerima TLS; pindah wajib TLS"
                        + " (tls_required) dibatalkan tanpa koneksi plaintext. Aktifkan TLS di server DB lalu ulangi", failure));
            }
            if (each instanceof SSLException || each instanceof GeneralSecurityException
                    || text.contains("certificate") || (text.contains("hostname") && text.contains("verified"))) {
                return Optional.of(new MoveTlsException(FAILED, "verifikasi TLS server DB " + where + " gagal ("
                        + each.getMessage() + "); pindah wajib TLS (tls_required) dibatalkan tanpa koneksi plaintext."
                        + " Periksa sertifikat server dan app.database.tls.ca-path", failure));
            }
        }
        return Optional.empty();
    }
}
