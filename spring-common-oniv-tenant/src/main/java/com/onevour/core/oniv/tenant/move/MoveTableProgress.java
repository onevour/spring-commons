package com.onevour.core.oniv.tenant.move;

import lombok.Data;

/**
 * Progres salin satu tabel pada pindah DB online (tabel {@value JdbcMoveStore#TABLES} di database utama): salin keyset
 * yang terputus lanjut dari {@link #lastPk}, tabel yang {@link #done} dilewati.
 */
@Data
public class MoveTableProgress {

    /** cara tabel disalin */
    public enum Mode {
        /** per chunk urut primary key selagi tenant ACTIVE; perubahan dikejar change capture */
        KEYSET,
        /** tanpa primary key / id baru di tujuan: disalin utuh saat cutover (tenant maintenance) */
        FULL,
        /** {@link TenantTable#onlyIfTargetEmpty()} dan tujuan sudah berisi: tidak disalin */
        SKIPPED
    }

    private String tableName;
    /** urutan salin (induk dulu) */
    private int ordinal;
    private Mode mode;
    /** nilai primary key baris terakhir yang sudah di-commit di tujuan, JSON array teks; null = belum mulai */
    private String lastPk;
    private long rowsCopied;
    private boolean done;

    public static MoveTableProgress of(String tableName, int ordinal, Mode mode) {
        MoveTableProgress progress = new MoveTableProgress();
        progress.setTableName(tableName);
        progress.setOrdinal(ordinal);
        progress.setMode(mode);
        progress.setDone(mode == Mode.SKIPPED);
        return progress;
    }
}
