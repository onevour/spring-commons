package com.onevour.core.oniv.tenant.move;

import com.onevour.core.oniv.tenant.RoutedTenant;
import com.onevour.core.oniv.tenant.provisioning.NotSupportedException;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/**
 * Hook aplikasi untuk pindah DB: hanya menyebut tabel dan baris mana milik tenant (database SHARED berisi banyak
 * tenant). Penyalinan dan penghapusan dilakukan library ({@link TenantRows}), sama di semua aplikasi. Tidak di-override
 * = pindah DB tidak didukung (501).
 */
public interface TenantDataMover {

    /**
     * Tabel tenant di database [connection], urut induk dulu (lihat {@link TenantTables#order}). Untuk
     * {@link MovePurpose#REMOVE} library menghapus dengan urutan terbalik. Tabel yang tidak boleh dihapus (katalog,
     * data company yang masih dipakai site lain) tidak dimasukkan ke daftar REMOVE.
     *
     * @param connection database asal (COPY) atau database yang dihapus (REMOVE), transaksi sudah disiapkan
     *                   {@link #prepare}
     */
    default List<TenantTable> tables(Connection connection, RoutedTenant tenant, MovePurpose purpose) throws SQLException {
        throw new NotSupportedException("move");
    }

    /**
     * cek tambahan sebelum baris pertama ditulis (mis. key unik yang sudah dipakai tenant lain di tujuan); lempar
     * exception = salin batal tanpa menulis apa pun
     */
    default void beforeCopy(Connection source, Connection target, List<TenantTable> tables) throws SQLException {
    }

    /** dipanggil di awal setiap transaksi yang dibuka library (mis. menyalakan bypass RLS untuk transaksi itu) */
    default void prepare(Connection connection) throws SQLException {
    }
}
