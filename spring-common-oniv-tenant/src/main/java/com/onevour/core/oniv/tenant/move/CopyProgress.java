package com.onevour.core.oniv.tenant.move;

import java.util.List;

/**
 * Tempat {@link TenantRows} menyimpan progres salin online per tabel (di service: {@link MoveStore}, tabel
 * {@value JdbcMoveStore#TABLES}). Disimpan setelah tiap chunk di-commit di tujuan.
 */
public interface CopyProgress {

    /** progres yang tersimpan, urut {@link MoveTableProgress#getOrdinal()}; kosong = salin belum pernah mulai */
    List<MoveTableProgress> tables();

    void save(MoveTableProgress progress);
}
