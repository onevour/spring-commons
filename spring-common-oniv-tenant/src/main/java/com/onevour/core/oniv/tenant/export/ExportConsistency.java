package com.onevour.core.oniv.tenant.export;

import java.util.Locale;

/**
 * Cara ekspor membaca tabel tenant. Makin konsisten, makin lama transaksi baca terbuka, dan selama itu database tidak
 * bisa membersihkan versi baris lama (PostgreSQL: vacuum tertahan, MariaDB: undo log tumbuh) untuk semua tenant di
 * database yang sama.
 * <ul>
 * <li>{@link #SNAPSHOT}: semua tabel dalam satu transaksi snapshot; konsisten antar tabel. Untuk tenant kecil atau
 * database DEDICATED (yang tertahan hanya data tenant itu sendiri).</li>
 * <li>{@link #TABLE}: satu transaksi snapshot per tabel; tiap tabel konsisten, antar tabel bisa beda beberapa
 * detik / menit. Untuk tenant besar di database bersama.</li>
 * <li>{@link #CHUNK}: transaksi pendek per {@value com.onevour.core.oniv.tenant.archive.TenantRowReader#CHUNK} baris;
 * tidak menahan apa pun, baris yang berubah selama ekspor bisa tidak konsisten di dalam satu tabel.</li>
 * <li>{@link #AUTO} (baku): {@link #SNAPSHOT} bila database DEDICATED / ISOLATED atau perkiraan ukuran tenant di bawah
 * {@code onevour.tenant.export.snapshot-max-bytes}, selain itu {@link #TABLE}.</li>
 * </ul>
 * Transaksi snapshot (ekspor atau tabel) yang terbuka lebih lama dari {@code onevour.tenant.export.snapshot-max-duration}
 * diakhiri; sisa tabel itu dibaca per chunk dan manifest mencatatnya.
 */
public enum ExportConsistency {

    AUTO, SNAPSHOT, TABLE, CHUNK;

    /** nilai konfigurasi; kosong = AUTO. Nilai lama {@code snapshot=false} dipetakan pemanggil ke CHUNK */
    public static ExportConsistency parse(String value) {
        if (value == null || value.trim().isEmpty()) return AUTO;
        try {
            return valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("onevour.tenant.export.consistency harus AUTO, SNAPSHOT, TABLE atau CHUNK, bukan " + value.trim());
        }
    }
}
