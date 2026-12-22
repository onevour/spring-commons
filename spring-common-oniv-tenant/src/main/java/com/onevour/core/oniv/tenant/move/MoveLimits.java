package com.onevour.core.oniv.tenant.move;

import lombok.Data;

import java.time.Duration;

/**
 * Batas pindah DB online (properti {@code onevour.tenant.move.*}). Nilai baku dipilih supaya tenant tidak pernah
 * maintenance lama dan trigger tidak tertinggal.
 */
@Data
public class MoveLimits {

    /** sisa perubahan di bawah ini = READY (dikejar habis saat cutover) */
    private long readyPending = 1_000;

    /** batas waktu mengejar perubahan sampai READY setelah salin keyset selesai; lewat = FAILED "perubahan tidak terkejar" */
    private Duration catchUpLimit = Duration.ofHours(2);

    /** batas putaran mengejar sampai READY; 0 = tanpa batas putaran (hanya waktu) */
    private long maxRounds = 0;

    /** batas tenant maintenance saat cutover (dihitung dari POST cutover); lewat = dibatalkan, tenant tetap di asal */
    private Duration cutoverLimit = Duration.ofMinutes(10);

    /** batas menunggu POST cutover setelah READY; lewat = dibatalkan */
    private Duration cutoverWait = Duration.ofHours(24);

    /** sisa perubahan di atas ini = WARN di log (tabel log perubahan membesar) */
    private long pendingWarn = 100_000;

    /** tabel tanpa penangkap perubahan yang lebih besar dari ini tidak disalin saat cutover: dibatalkan */
    private long fullCopyMaxRows = 100_000;

    /**
     * kecepatan salin utuh saat cutover untuk perkiraan lama maintenance. Baku 10.000 baris/detik: sepertiga dari yang
     * terukur di LargeTenantIT (PostgreSQL ~33.000, MariaDB ~50.000 baris/detik, docker lokal), karena jaringan dan beban
     * prod lebih lambat.
     */
    private long fullCopyRowsPerSecond = 10_000;

    /**
     * target lama salin utuh saat cutover; perkiraan di atas ini = pindah online ditolak (409 ONLINE_MOVE_NOT_SUITABLE)
     * saat POST move dan FAILED saat READY. Batas keras tetap {@link #cutoverLimit}.
     */
    private Duration cutoverTarget = Duration.ofMinutes(5);

    /** jeda putaran kejar bila tidak ada perubahan baru */
    private Duration syncPoll = Duration.ofSeconds(5);

    /** jeda cek ulang trigger dan tabel baru selama SYNCING */
    private Duration recheck = Duration.ofMinutes(1);

    /** heartbeat pemilik pindah lebih tua dari ini = instance pemilik dianggap mati, pindah diambil instance lain */
    private Duration ownerStale = Duration.ofMinutes(2);

    /** jeda heartbeat pemilik dan cek pindah yang pemiliknya mati */
    private Duration ownerHeartbeat = Duration.ofSeconds(30);
}
