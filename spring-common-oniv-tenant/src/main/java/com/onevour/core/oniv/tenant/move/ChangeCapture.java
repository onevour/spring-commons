package com.onevour.core.oniv.tenant.move;

import com.onevour.core.oniv.tenant.RoutedTenant;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pengejar perubahan baris tenant selama pindah DB online. Implementasi library: {@link TriggerChangeCapture} (trigger
 * log perubahan, PostgreSQL dan MariaDB): {@link #catchUp} menguras log dan menyalin ulang baris per primary key lewat
 * {@link Applier} ({@link TenantRows#recopy}).
 * Urutan pemakaian oleh {@link TenantMoveService}:
 * <ol>
 * <li>{@link #start} sebelum salin keyset pertama, supaya tidak ada perubahan yang terlewat;</li>
 * <li>{@link #copied} setelah salin keyset semua tabel selesai;</li>
 * <li>{@link #catchUp} berulang sampai {@link #pending} di bawah ambang (READY);</li>
 * <li>cutover (tenant maintenance): {@link #awaitCaughtUp} sampai 0, lalu {@link #stop}.</li>
 * </ol>
 * Semua method harus aman diulang (pindah dilanjutkan setelah restart, gagal di tengah); {@link #stop} juga dipanggil
 * saat pindah dibatalkan dan wajib membuang semua sisa (slot replikasi, publication, trigger, tabel log).
 */
public interface ChangeCapture {

    /** tanpa pengejar: pindah DB online tidak didukung (404 NOT_IMPLEMENTED, oniv memakai pindah biasa) */
    ChangeCapture NONE = new ChangeCapture() {
        @Override
        public boolean isSupported() {
            return false;
        }

        @Override
        public java.util.Set<String> start(DataSource source, DataSource target, RoutedTenant tenant, List<TenantTable> tables) {
            return java.util.Collections.emptySet();
        }

        @Override
        public long catchUp(DataSource source, DataSource target, RoutedTenant tenant, Applier applier) {
            return 0;
        }

        @Override
        public long pending(DataSource source, DataSource target, RoutedTenant tenant) {
            return 0;
        }

        @Override
        public boolean awaitCaughtUp(DataSource source, DataSource target, RoutedTenant tenant, Applier applier, Duration timeout) {
            return true;
        }

        @Override
        public void stop(DataSource source, DataSource target, RoutedTenant tenant) {
        }
    };

    /** salin ulang baris per primary key (tabel -> nilai primary key per baris); disediakan service */
    interface Applier {
        long recopy(Map<String, List<List<Object>>> changes);
    }

    /** jenis perubahan; hanya informasi, {@link TenantRows#recopy} memutuskan dari isi asal */
    enum Op {
        INSERT, UPDATE, DELETE
    }

    /** satu perubahan: id log (0 = tanpa log), tabel, nilai primary key (urut kolom primary key), jenis */
    final class Change {
        private final long id;
        private final String table;
        private final List<Object> pk;
        private final Op op;

        public Change(String table, List<Object> pk, Op op) {
            this(0, table, pk, op);
        }

        public Change(long id, String table, List<Object> pk, Op op) {
            this.id = id;
            this.table = Objects.requireNonNull(table, "table");
            this.pk = Objects.requireNonNull(pk, "pk");
            this.op = op;
        }

        public long getId() {
            return id;
        }

        public String getTable() {
            return table;
        }

        public List<Object> getPk() {
            return pk;
        }

        public Op getOp() {
            return op;
        }

        @Override
        public String toString() {
            return op + " " + table + " " + pk;
        }
    }

    /** false = tidak ada pengejar; {@link TenantMoveService} menolak pindah online */
    default boolean isSupported() {
        return true;
    }

    /**
     * true = perubahan baris tabel ini bisa ditangkap (mis. syarat tenant kolom langsung, bukan subquery). false = tabel
     * disalin utuh saat cutover (tenant maintenance), jadi harus kecil.
     */
    default boolean captures(TenantTable table) {
        return true;
    }

    /**
     * mulai / pastikan penangkapan perubahan baris {@code tables} tenant di asal. Aman diulang: yang sudah terpasang
     * tidak disentuh (tanpa kunci DDL).
     *
     * @return tabel yang penangkapnya baru dipasang pada panggilan ini (tabel yang dibuat ulang di tengah pindah kehilangan
     * penangkapnya: service menyalin ulang tabel itu dari awal)
     */
    java.util.Set<String> start(DataSource source, DataSource target, RoutedTenant tenant, List<TenantTable> tables);

    /** salin keyset selesai */
    default void copied(DataSource source, DataSource target, RoutedTenant tenant) {
    }

    /**
     * satu putaran kejar perubahan
     *
     * @return jumlah perubahan yang diterapkan pada putaran ini (0 = tidak ada yang baru)
     */
    long catchUp(DataSource source, DataSource target, RoutedTenant tenant, Applier applier);

    /** perubahan yang belum sampai di tujuan (baris log, atau lag replikasi) */
    long pending(DataSource source, DataSource target, RoutedTenant tenant);

    /**
     * cutover: tenant maintenance, tidak ada penulisan baru; kejar sampai {@link #pending} = 0
     *
     * @return false = belum habis dalam {@code timeout}
     */
    boolean awaitCaughtUp(DataSource source, DataSource target, RoutedTenant tenant, Applier applier, Duration timeout)
            throws InterruptedException;

    /** berhenti dan buang semua sisa di asal dan tujuan */
    void stop(DataSource source, DataSource target, RoutedTenant tenant);

    /**
     * Dasar pengejar berbasis log perubahan (MariaDB: trigger ke tabel log): {@link #drain} mengambil perubahan tertua,
     * library membaca ulang barisnya dari asal.
     */
    abstract class Draining implements ChangeCapture {

        /** perubahan per putaran (baku) */
        public static final int DRAIN = 5_000;

        private int drainBatch = DRAIN;

        /** perubahan per putaran; lebih kecil = putaran lebih pendek (test, database asal yang sibuk) */
        public void setDrainBatch(int drainBatch) {
            this.drainBatch = drainBatch;
        }

        /**
         * ambil dan lepaskan paling banyak {@code maxRows} perubahan tertua, urut terjadinya. Perubahan yang sudah
         * dikembalikan dianggap selesai: dilepas hanya setelah {@link Applier} berhasil (lihat {@link #release}).
         */
        protected abstract List<Change> drain(DataSource source, RoutedTenant tenant, int maxRows);

        /** perubahan hasil {@link #drain} sudah diterapkan di tujuan; baku: tidak ada (drain sudah melepas) */
        protected void release(DataSource source, RoutedTenant tenant, List<Change> changes) {
        }

        @Override
        public long catchUp(DataSource source, DataSource target, RoutedTenant tenant, Applier applier) {
            List<Change> changes = drain(source, tenant, drainBatch);
            if (changes.isEmpty()) return 0;
            Map<String, List<List<Object>>> byTable = new java.util.LinkedHashMap<>();
            for (Change change : changes) byTable.computeIfAbsent(change.getTable(), k -> new java.util.ArrayList<>()).add(change.getPk());
            applier.recopy(byTable);
            release(source, tenant, changes);
            return changes.size();
        }

        @Override
        public boolean awaitCaughtUp(DataSource source, DataSource target, RoutedTenant tenant, Applier applier, Duration timeout)
                throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (true) {
                long applied = catchUp(source, target, tenant, applier);
                if (applied == 0 && pending(source, target, tenant) == 0) return true;
                if (System.nanoTime() >= deadline) return false;
                // ** sisa yang belum commit (transaksi terakhir sebelum maintenance): tunggu sebentar
                if (applied == 0) Thread.sleep(200);
            }
        }
    }
}
