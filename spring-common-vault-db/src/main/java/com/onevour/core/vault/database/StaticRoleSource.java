package com.onevour.core.vault.database;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

/**
 * Static role: membaca {backend}/static-creds/{role}, lalu membaca lagi tepat setelah ttl habis (saat Vault mengganti
 * password) ditambah cek berkala sebagai pengaman. Password berubah = onChange dipanggil.
 */
class StaticRoleSource {

    private static final Logger log = LoggerFactory.getLogger(StaticRoleSource.class);

    /** jeda minimum antar baca terjadwal satu role, juga saat Vault belum mengganti password tepat di ttl */
    static final Duration MIN_DELAY = Duration.ofSeconds(5);

    private final VaultOperations vault;

    private final String backend;

    private final Duration grace;

    private final ScheduledExecutorService scheduler;

    private final BiConsumer<String, DbCredential> onChange;

    private final Map<String, DbCredential> current = new ConcurrentHashMap<>();

    private final Map<String, ScheduledFuture<?>> next = new ConcurrentHashMap<>();

    StaticRoleSource(VaultOperations vault, String backend, Duration poll, Duration grace,
                     ScheduledExecutorService scheduler, BiConsumer<String, DbCredential> onChange) {
        this.vault = vault;
        this.backend = backend;
        this.grace = grace;
        this.scheduler = scheduler;
        this.onChange = onChange;
        long pollMillis = poll.toMillis();
        if (pollMillis > 0) scheduler.scheduleWithFixedDelay(this::refreshAll, pollMillis, pollMillis, TimeUnit.MILLISECONDS);
    }

    /** kredensial role saat ini; dibaca dari Vault bila belum pernah. Gagal baca = exception. */
    DbCredential current(String role) {
        DbCredential credential = current.get(role);
        return Objects.nonNull(credential) ? credential : refresh(role);
    }

    /** baca ulang role dari Vault; password berubah = onChange */
    synchronized DbCredential refresh(String role) {
        DbCredential fresh = read(role);
        DbCredential previous = current.put(role, fresh);
        if (Objects.nonNull(previous) && !fresh.sameLogin(previous)) {
            log.info("password user database {} diganti Vault (static role {})", fresh.getUsername(), role);
            onChange.accept(role, fresh);
        }
        schedule(role, fresh.getTtl());
        return fresh;
    }

    /** baca sekali tanpa diikuti rotasinya */
    DbCredential read(String role) {
        String path = backend + "/static-creds/" + role;
        VaultResponse response = vault.read(path);
        Map<String, Object> data = Objects.isNull(response) ? null : response.getData();
        if (Objects.isNull(data)) throw new IllegalStateException("Vault tidak memberi kredensial " + path);
        return Credentials.from(path, data, Duration.ofSeconds(seconds(data.get("ttl"))));
    }

    private void refreshAll() {
        current.keySet().forEach(this::refreshQuietly);
    }

    private void refreshQuietly(String role) {
        try {
            refresh(role);
        } catch (RuntimeException e) {
            // ** pool tetap jalan dengan koneksi yang sudah terbuka; dicoba lagi di jadwal berikutnya
            log.warn("kredensial Vault static role {} gagal dibaca ulang: {}", role, e.getMessage());
            schedule(role, Duration.ZERO);
        }
    }

    private void schedule(String role, Duration ttl) {
        Duration delay = ttl.plus(grace);
        if (delay.compareTo(MIN_DELAY) < 0) delay = MIN_DELAY;
        ScheduledFuture<?> previous = next.put(role, scheduler.schedule(() -> refreshQuietly(role), delay.toMillis(), TimeUnit.MILLISECONDS));
        if (Objects.nonNull(previous)) previous.cancel(false);
    }

    private static long seconds(Object ttl) {
        if (ttl instanceof Number) return ((Number) ttl).longValue();
        if (Objects.isNull(ttl)) return 0;
        try {
            return Long.parseLong(ttl.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
