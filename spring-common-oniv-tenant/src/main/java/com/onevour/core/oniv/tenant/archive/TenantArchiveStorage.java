package com.onevour.core.oniv.tenant.archive;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.function.Consumer;

/**
 * Tempat arsip tenant (bucket arsip terpisah di prod; folder lokal di dev / test). Disediakan aplikasi sebagai bean,
 * atau {@link LocalArchiveStorage} dari properti {@code onevour.tenant.archive.local-dir}. Isi yang ditulis library
 * sudah terenkripsi; storage tidak perlu mengenkripsi lagi.
 */
public interface TenantArchiveStorage {

    /** objek baru; ditutup = selesai diunggah */
    OutputStream create(String key) throws IOException;

    InputStream open(String key) throws IOException;

    /** semua key di bawah prefix (untuk pulihkan file) */
    void list(String prefix, Consumer<String> keys) throws IOException;

    /** hapus semua objek di bawah prefix (arsip kedaluwarsa) */
    void deleteAll(String prefix) throws IOException;
}
