package com.onevour.core.oniv.tenant.move;

import lombok.extern.slf4j.Slf4j;

import java.sql.SQLException;
import java.time.Duration;

/**
 * Batas tunggu kunci untuk DDL pindah DB yang mengunci tabel aplikasi (CREATE / DROP TRIGGER, ALTER TABLE .. DISABLE
 * TRIGGER): DDL yang antre di belakang transaksi panjang menahan semua penulis tabel itu selama ia menunggu. Jadi DDL
 * menunggu paling lama {@link #LOCK}, lalu mundur dan dicoba lagi setelah jeda yang makin panjang
 * ({@link #backoff}); penulis aplikasi tertahan paling lama {@link #LOCK} per percobaan.
 */
@Slf4j
public final class LockRetry {

    /** batas tunggu kunci satu percobaan DDL */
    public static final Duration LOCK = Duration.ofSeconds(2);

    /** percobaan sebelum gagal; jeda di antaranya 1, 2, 4, 8 detik */
    static final int ATTEMPTS = 5;

    private static final Duration MAX_BACKOFF = Duration.ofSeconds(8);

    /** satu percobaan; dipanggil lagi dari awal setelah rollback */
    public interface Attempt {
        void run() throws SQLException;
    }

    /** jeda antar percobaan; diganti di test */
    public interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    public static final Sleeper THREAD = duration -> Thread.sleep(duration.toMillis());

    private LockRetry() {
    }

    /** jeda setelah percobaan ke-{@code attempt} (mulai 1) */
    static Duration backoff(int attempt) {
        long seconds = 1L << Math.min(attempt - 1, 30);
        Duration duration = Duration.ofSeconds(seconds);
        return duration.compareTo(MAX_BACKOFF) > 0 ? MAX_BACKOFF : duration;
    }

    /**
     * jalankan {@code attempt}; tunggu kunci lewat batas = {@code rollback} lalu coba lagi. Error lain, atau percobaan
     * habis, dilempar dengan nama pekerjaan dan jumlah percobaan.
     */
    public static void run(String what, Attempt attempt, Runnable rollback, Sleeper sleeper) throws SQLException {
        for (int tried = 1; ; tried++) {
            try {
                attempt.run();
                return;
            } catch (SQLException e) {
                rollback.run();
                if (!lockTimeout(e)) throw e;
                if (tried >= ATTEMPTS) {
                    throw new SQLException(what + " menunggu kunci tabel lebih dari " + LOCK.getSeconds() + " detik (" + tried
                            + " percobaan): " + e.getMessage(), e.getSQLState(), e.getErrorCode(), e);
                }
                Duration pause = backoff(tried);
                log.warn("{} menunggu kunci lebih dari {} detik, dicoba lagi dalam {} detik ({}/{})", what, LOCK.getSeconds(),
                        pause.getSeconds(), tried, ATTEMPTS);
                try {
                    sleeper.sleep(pause);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new SQLException(what + " dihentikan", interrupted);
                }
            }
        }
    }

    /** PostgreSQL 55P03 lock_not_available, MariaDB 1205 lock wait / metadata lock timeout */
    static boolean lockTimeout(SQLException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException) {
                SQLException sql = (SQLException) cause;
                if ("55P03".equals(sql.getSQLState()) || sql.getErrorCode() == 1205) return true;
            }
        }
        return false;
    }
}
