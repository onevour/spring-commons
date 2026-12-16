package com.onevour.core.oniv.tenant.move;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Satu tabel yang ikut pindah DB dan syarat baris milik tenant. Dibuat aplikasi di {@link TenantDataMover#tables};
 * library yang menyalin / menghapus (per batch, sama di semua aplikasi).
 * <p>
 * Syarat {@code where} memakai parameter {@code ?} berurutan sesuai {@code params}. Parameter berupa
 * {@link java.util.Collection} diikat sebagai array (PostgreSQL {@code = any(?)}).
 */
public final class TenantTable {

    private final String name;

    private final String where;

    private final List<Object> params;

    private boolean copied = true;

    private boolean onlyIfTargetEmpty;

    private String newIdColumn;

    private boolean newIdsOnlyWhenShared;

    private TenantTable(String name, String where, List<Object> params) {
        this.name = Objects.requireNonNull(name, "name");
        this.where = where;
        this.params = params;
    }

    /** baris tabel [name] yang memenuhi [where] */
    public static TenantTable rows(String name, String where, Object... params) {
        Objects.requireNonNull(where, "where");
        return new TenantTable(name, where, Collections.unmodifiableList(Arrays.asList(params)));
    }

    /** semua baris tabel (mis. katalog global yang ikut disalin ke database tujuan yang masih kosong) */
    public static TenantTable all(String name) {
        return new TenantTable(name, null, Collections.emptyList());
    }

    /** tidak disalin, hanya dihapus (sesi login, kode sekali pakai) */
    public TenantTable removeOnly() {
        this.copied = false;
        return this;
    }

    /**
     * disalin hanya bila tujuan belum punya baris yang memenuhi syarat (data bersama beberapa tenant, katalog);
     * tujuan sudah berisi = dilewati, bukan gagal
     */
    public TenantTable onlyIfTargetEmpty() {
        this.onlyIfTargetEmpty = true;
        return this;
    }

    /**
     * kolom id otomatis (auto_increment / serial) tidak ikut disalin: tujuan memberi id baru. Hanya untuk tabel
     * tanpa anak yang merujuk id itu.
     */
    public TenantTable newIds(String column) {
        this.newIdColumn = Objects.requireNonNull(column, "column");
        return this;
    }

    /**
     * seperti {@link #newIds}, tetapi hanya bila tabel tujuan sudah berisi baris (tenant lain): tujuan kosong tetap
     * memakai id asal
     */
    public TenantTable newIdsWhenTargetShared(String column) {
        newIds(column);
        this.newIdsOnlyWhenShared = true;
        return this;
    }

    public boolean isNewIdsOnlyWhenShared() {
        return newIdsOnlyWhenShared;
    }

    public String getName() {
        return name;
    }

    public String getWhere() {
        return where;
    }

    public List<Object> getParams() {
        return params;
    }

    public boolean isCopied() {
        return copied;
    }

    public boolean isOnlyIfTargetEmpty() {
        return onlyIfTargetEmpty;
    }

    public String getNewIdColumn() {
        return newIdColumn;
    }

    @Override
    public String toString() {
        return name;
    }
}
