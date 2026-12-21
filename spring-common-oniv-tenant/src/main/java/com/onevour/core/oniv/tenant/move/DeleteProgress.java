package com.onevour.core.oniv.tenant.move;

/**
 * Progres hapus bertahap per tabel (purge yang bisa dilanjutkan setelah restart). Tabel yang {@link #done} dilewati;
 * {@link #deleted} dipanggil setelah tiap batch di-commit.
 */
public interface DeleteProgress {

    DeleteProgress NONE = new DeleteProgress() {
    };

    /** true = tabel sudah selesai dihapus pada percobaan sebelumnya */
    default boolean done(String table) {
        return false;
    }

    /** satu batch tabel di-commit; {@code finished} = tidak ada lagi baris tenant di tabel itu */
    default void deleted(String table, long rows, boolean finished) {
    }
}
