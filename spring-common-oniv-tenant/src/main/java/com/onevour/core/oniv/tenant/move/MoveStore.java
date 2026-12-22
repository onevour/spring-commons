package com.onevour.core.oniv.tenant.move;

import java.util.List;
import java.util.Optional;

/** Penyimpanan tahap pindah DB (tabel oniv_tenant_move di database utama). */
public interface MoveStore {

    Optional<MoveRecord> find(String tenantKey);

    List<MoveRecord> running();

    void save(MoveRecord record);

    /**
     * ganti tahap hanya bila tahap sekarang {@code from} (cutover diminta dari instance lain selagi salin berjalan)
     *
     * @return false = tahap sudah berubah
     */
    default boolean transition(String tenantKey, MoveStage from, MoveStage to, long now) {
        Optional<MoveRecord> current = find(tenantKey);
        if (!current.isPresent() || current.get().getStage() != from) return false;
        MoveRecord record = current.get();
        record.setStage(to);
        if (to == MoveStage.CUTOVER) record.setCutoverAt(now);
        record.setError(null);
        record.setUpdatedAt(now);
        save(record);
        return true;
    }

    /** simpan angka progres pindah online saja; tahap tidak disentuh */
    default void progress(MoveRecord record) {
        find(record.getTenantKey()).ifPresent(current -> {
            current.setSynced(record.isSynced());
            current.setRowsCopied(record.getRowsCopied());
            current.setTablesDone(record.getTablesDone());
            current.setTablesTotal(record.getTablesTotal());
            current.setPendingChanges(record.getPendingChanges());
            current.setRounds(record.getRounds());
            current.setUpdatedAt(record.getUpdatedAt());
            save(current);
        });
    }

    /** pindah online yang FAILED sejak {@code since} (epoch ms): sisa trigger dibersihkan saat start */
    default List<MoveRecord> failedOnline(long since) {
        return java.util.Collections.emptyList();
    }

    /** progres salin online per tabel, urut ordinal */
    default List<MoveTableProgress> tables(String tenantKey) {
        throw new UnsupportedOperationException("penyimpanan pindah DB ini tidak mendukung pindah online");
    }

    default void saveTable(String tenantKey, MoveTableProgress progress) {
        throw new UnsupportedOperationException("penyimpanan pindah DB ini tidak mendukung pindah online");
    }

    /** buang progres per tabel (pindah baru, selesai, atau dibatalkan) */
    default void clearTables(String tenantKey) {
    }
}
