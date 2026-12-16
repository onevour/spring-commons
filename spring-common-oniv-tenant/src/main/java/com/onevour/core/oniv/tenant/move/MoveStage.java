package com.onevour.core.oniv.tenant.move;

/** Tahap pindah DB satu tenant, disimpan di database utama supaya bertahan saat restart. */
public enum MoveStage {
    /** registry MOVING, tenant hanya baca; tunggu instance lain melihatnya */
    READ_ONLY,
    /** menyalin data ke tujuan */
    COPYING,
    /** salinan selesai; GET status = DONE, menunggu oniv mengganti database di registry */
    SWITCHING,
    /** registry sudah di tujuan; data di asal dihapus */
    CLEANING,
    DONE,
    FAILED;

    public boolean isRunning() {
        return this != DONE && this != FAILED;
    }
}
