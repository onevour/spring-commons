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
            current.setFullCopyTables(record.getFullCopyTables());
            current.setFullCopyRows(record.getFullCopyRows());
            current.setCutoverEstimateSeconds(record.getCutoverEstimateSeconds());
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

    /** true = {@link #claim} sungguhan (banyak instance); baku false = satu instance, klaim selalu berhasil */
    default boolean claims() {
        return false;
    }

    /**
     * ambil pindah tenant untuk {@code owner} secara atomik: hanya bila belum ada pemilik, pemiliknya sendiri, atau
     * heartbeat pemilik lebih tua dari {@code staleBefore}. Pemilik tidak disentuh {@link #save}.
     *
     * @return false = dijalankan instance lain yang masih hidup
     */
    default boolean claim(String tenantKey, String owner, long now, long staleBefore) {
        return true;
    }

    /** @return false = pindah sudah diambil instance lain (pemilik ini berhenti tanpa mengubah tahap) */
    default boolean heartbeat(String tenantKey, String owner, long now) {
        return true;
    }

    /** lepas klaim (pekerjaan selesai / berhenti di instance ini) */
    default void unclaim(String tenantKey, String owner) {
    }
}
