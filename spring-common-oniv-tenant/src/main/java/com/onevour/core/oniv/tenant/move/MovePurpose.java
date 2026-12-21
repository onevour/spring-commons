package com.onevour.core.oniv.tenant.move;

/** untuk apa daftar tabel tenant diminta: salin (asal ke tujuan) atau hapus (asal setelah pindah, salinan gagal) */
public enum MovePurpose {

    COPY,

    REMOVE,

    /**
     * hapus permanen tenant yang dicabut (purge oniv): semua baris tenant, termasuk data company / site / user / sesi
     * yang tidak ikut REMOVE. Tidak didukung aplikasi = 501.
     */
    PURGE
}
