package com.onevour.core.vault.database;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.vault.core.lease.SecretLeaseContainer;
import org.springframework.vault.core.lease.domain.Lease;
import org.springframework.vault.core.lease.domain.RequestedSecret;
import org.springframework.vault.core.lease.event.SecretLeaseCreatedEvent;
import org.springframework.vault.core.lease.event.SecretLeaseEvent;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * Role dinamis: lease rotating {backend}/creds/{role} di SecretLeaseContainer, diperpanjang otomatis dan diganti user
 * baru saat lease tidak bisa diperpanjang lagi (max_ttl). User baru = onChange dipanggil.
 */
class DynamicRoleSource {

    private static final Logger log = LoggerFactory.getLogger(DynamicRoleSource.class);

    private final SecretLeaseContainer leases;

    private final String backend;

    private final Duration maxWait;

    private final BiConsumer<String, DbCredential> onChange;

    /** secret yang diminta kelas ini -> role (lease lain di container yang sama tidak ikut) */
    private final Map<RequestedSecret, String> requested = new ConcurrentHashMap<>();

    private final Map<String, DbCredential> current = new ConcurrentHashMap<>();

    private final Map<String, String> errors = new ConcurrentHashMap<>();

    DynamicRoleSource(SecretLeaseContainer leases, String backend, Duration wait, BiConsumer<String, DbCredential> onChange) {
        this.leases = leases;
        this.backend = backend;
        this.maxWait = wait;
        this.onChange = onChange;
        start(leases);
        leases.addLeaseListener(this::onLease);
        leases.addErrorListener((event, e) -> {
            String role = requested.get(event.getSource());
            if (Objects.isNull(role)) return;
            errors.put(role, e.getMessage());
            // ** sudah punya kredensial: biasanya perpanjangan lease lama di max_ttl ("lease not found") dan container
            // langsung meminta lease baru; pool tetap jalan, jadi cukup INFO
            if (current.containsKey(role)) log.info("lease Vault {} tidak bisa diperpanjang lagi, user baru diminta: {}", path(role), e.getMessage());
            else log.error("lease Vault {} gagal: {}", path(role), e.getMessage());
        });
    }

    /** kredensial role saat ini; lease diminta bila belum, menunggu paling lama wait */
    DbCredential current(String role) {
        synchronized (this) {
            if (!requested.containsValue(role)) {
                RequestedSecret secret = RequestedSecret.rotating(path(role));
                requested.put(secret, role);
                errors.remove(role);
                leases.addRequestedSecret(secret);
            }
        }
        return await(role);
    }

    String path(String role) {
        return backend + "/creds/" + role;
    }

    /**
     * container dari Spring Cloud Vault sudah dimulai saat bootstrap; start() idempoten. Belum dimulai = permintaan
     * hanya mengantre sampai batas waktu, jadi dimulai di sini. Belum diinisialisasi = biarkan, Spring yang memulai.
     */
    private static void start(SecretLeaseContainer leases) {
        try {
            leases.start();
        } catch (IllegalStateException e) {
            log.warn("SecretLeaseContainer belum bisa dimulai: {}", e.getMessage());
        }
    }

    private void onLease(SecretLeaseEvent event) {
        if (!(event instanceof SecretLeaseCreatedEvent)) return;
        String role = requested.get(event.getSource());
        if (Objects.isNull(role)) return;
        Lease lease = event.getLease();
        Duration ttl = Objects.isNull(lease) ? Duration.ZERO : lease.getLeaseDuration();
        DbCredential credential = Credentials.from(path(role), ((SecretLeaseCreatedEvent) event).getSecrets(), ttl);
        DbCredential previous;
        synchronized (this) {
            previous = current.put(role, credential);
            notifyAll();
        }
        if (Objects.nonNull(previous) && !credential.sameLogin(previous)) {
            log.info("user database dinamis role {} diganti Vault: {} -> {}", role, previous.getUsername(), credential.getUsername());
            onChange.accept(role, credential);
        }
    }

    private synchronized DbCredential await(String role) {
        long until = System.currentTimeMillis() + maxWait.toMillis();
        while (!current.containsKey(role)) {
            String error = errors.get(role);
            if (Objects.nonNull(error)) throw new IllegalStateException("Vault menolak kredensial " + path(role) + ": " + error);
            long left = until - System.currentTimeMillis();
            if (left <= 0) throw new IllegalStateException("kredensial Vault " + path(role) + " tidak diterima dalam " + maxWait.getSeconds() + " detik");
            try {
                wait(left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("menunggu kredensial Vault " + path(role) + " terputus", e);
            }
        }
        return current.get(role);
    }
}
