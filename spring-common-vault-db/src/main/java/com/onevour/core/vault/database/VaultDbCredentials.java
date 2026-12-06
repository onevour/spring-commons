package com.onevour.core.vault.database;

import com.zaxxer.hikari.HikariConfigMXBean;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.core.lease.SecretLeaseContainer;
import org.springframework.vault.support.VaultResponse;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Kredensial database dari Vault, dipasang ke pool Hikari dan diganti tanpa restart. Mode per role:
 * <ul>
 * <li>STATIC (static role): user tetap, Vault mengganti password sesuai jadwal. Password baru dipasang ke pool;
 * koneksi yang sedang terbuka tetap jalan (PostgreSQL / MariaDB tidak memutus sesi saat password diganti) dan diganti
 * alami oleh maxLifetime Hikari.</li>
 * <li>DYNAMIC (role dinamis): Vault membuat user baru setiap lease. User dan password baru dipasang ke pool dan koneksi
 * lama ditutup setelah selesai dipakai, karena user lama akan dihapus Vault saat lease-nya habis.</li>
 * </ul>
 * Password tidak pernah ditulis ke log.
 */
public class VaultDbCredentials implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(VaultDbCredentials.class);

    private final VaultOperations vault;

    private final String backend;

    private final Function<String, CredentialMode> modes;

    private final ScheduledExecutorService scheduler;

    private final StaticRoleSource statics;

    private final DynamicRoleSource dynamics;

    private final Map<String, Set<HikariDataSource>> pools = new ConcurrentHashMap<>();

    private final Map<String, List<Consumer<DbCredential>>> listeners = new ConcurrentHashMap<>();

    /**
     * @param leases SecretLeaseContainer Spring Cloud Vault; boleh null bila tidak ada role DYNAMIC
     * @param modes  mode per role
     */
    public VaultDbCredentials(VaultOperations vault, SecretLeaseContainer leases, String backend, Function<String, CredentialMode> modes,
                              Duration poll, Duration grace, Duration wait) {
        this(vault, leases, backend, modes, poll, grace, wait, Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "vault-db-credential");
            thread.setDaemon(true);
            return thread;
        }));
    }

    VaultDbCredentials(VaultOperations vault, SecretLeaseContainer leases, String backend, Function<String, CredentialMode> modes,
                       Duration poll, Duration grace, Duration wait, ScheduledExecutorService scheduler) {
        this.vault = vault;
        this.backend = backend;
        this.modes = modes;
        this.scheduler = scheduler;
        this.statics = new StaticRoleSource(vault, backend, poll, grace, scheduler, (role, credential) -> changed(role, credential, false));
        this.dynamics = Objects.isNull(leases) ? null : new DynamicRoleSource(leases, backend, wait, (role, credential) -> changed(role, credential, true));
    }

    public CredentialMode mode(String role) {
        CredentialMode mode = modes.apply(role);
        return Objects.isNull(mode) ? CredentialMode.STATIC : mode;
    }

    /** kredensial role saat ini; dibaca / diminta dari Vault bila belum. Gagal = exception (gagal start). */
    public DbCredential credential(String role) {
        return isDynamic(role) ? dynamics().current(role) : statics.current(role);
    }

    /**
     * baca ulang sekarang (misalnya setelah login database ditolak). STATIC: dibaca dari Vault dan dipasang ke pool bila
     * berubah; DYNAMIC: kredensial lease saat ini (penggantian user diatur lease container).
     */
    public DbCredential refresh(String role) {
        return isDynamic(role) ? dynamics().current(role) : statics.refresh(role);
    }

    /** pasang kredensial role ke pool dan ikutkan pool itu setiap kali Vault menggantinya */
    public void bind(String role, HikariDataSource dataSource) {
        DbCredential credential = credential(role);
        apply(dataSource, credential, false);
        pools.computeIfAbsent(role, key -> ConcurrentHashMap.newKeySet()).add(dataSource);
        log.info("pool database {} memakai user Vault {} role {} ({})", Objects.toString(dataSource.getPoolName(), role),
                mode(role), role, credential.getUsername());
    }

    /** lepas pool (misalnya pool tenant ditutup) */
    public void unbind(String role, HikariDataSource dataSource) {
        Set<HikariDataSource> bound = pools.get(role);
        if (Objects.nonNull(bound)) bound.remove(dataSource);
    }

    /** dipanggil setiap kali Vault mengganti kredensial role (untuk pemakai di luar pool Hikari) */
    public void addListener(String role, Consumer<DbCredential> listener) {
        listeners.computeIfAbsent(role, key -> new CopyOnWriteArrayList<>()).add(listener);
    }

    /**
     * kredensial untuk satu pekerjaan (provisioner): dibaca sekali, tidak diikuti rotasinya. DYNAMIC: lease dicabut saat
     * close(); STATIC: close() tidak mencabut apa pun.
     */
    public OneTimeCredential oneTime(String role) {
        if (!isDynamic(role)) return new OneTimeCredential(statics.read(role), () -> { });
        String path = backend + "/creds/" + role;
        VaultResponse response = vault.read(path);
        if (Objects.isNull(response) || Objects.isNull(response.getData())) {
            throw new IllegalStateException("Vault tidak memberi kredensial " + path);
        }
        Duration ttl = Duration.ofSeconds(response.getLeaseDuration());
        DbCredential credential = Credentials.from(path, response.getData(), ttl);
        String leaseId = response.getLeaseId();
        return new OneTimeCredential(credential, () -> revoke(path, leaseId));
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }

    private boolean isDynamic(String role) {
        return mode(role) == CredentialMode.DYNAMIC;
    }

    private DynamicRoleSource dynamics() {
        if (Objects.isNull(dynamics)) {
            throw new IllegalStateException("role DYNAMIC butuh SecretLeaseContainer (spring.cloud.vault.config.lifecycle.enabled=true)");
        }
        return dynamics;
    }

    private void changed(String role, DbCredential credential, boolean evict) {
        Set<HikariDataSource> bound = pools.getOrDefault(role, Set.of());
        bound.forEach(dataSource -> apply(dataSource, credential, evict));
        listeners.getOrDefault(role, List.of()).forEach(listener -> {
            try {
                listener.accept(credential);
            } catch (RuntimeException e) {
                log.error("listener kredensial role {} gagal: {}", role, e.getMessage(), e);
            }
        });
        log.info("kredensial role {} dipasang ke {} pool", role, bound.size());
    }

    private void revoke(String path, String leaseId) {
        if (Objects.isNull(leaseId) || leaseId.isEmpty()) return;
        try {
            vault.write("sys/leases/revoke", Map.of("lease_id", leaseId));
        } catch (RuntimeException e) {
            // ** lease tetap habis sendiri sesuai TTL role
            log.warn("lease {} gagal dicabut: {}", path, e.getMessage());
        }
    }

    private static void apply(HikariDataSource dataSource, DbCredential credential, boolean evict) {
        // ** pool belum jalan: setter biasa; sudah jalan: lewat MXBean (dibaca Hikari setiap membuat koneksi baru)
        HikariPoolMXBean pool = dataSource.getHikariPoolMXBean();
        if (Objects.isNull(pool)) {
            dataSource.setUsername(credential.getUsername());
            dataSource.setPassword(credential.getPassword());
            return;
        }
        HikariConfigMXBean config = dataSource.getHikariConfigMXBean();
        config.setUsername(credential.getUsername());
        config.setPassword(credential.getPassword());
        if (evict) pool.softEvictConnections();
    }
}
