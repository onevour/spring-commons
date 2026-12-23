package com.onevour.core.oniv.tenant.export;

import com.onevour.core.oniv.tenant.archive.TenantArchiveStorage;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * ekspor di storage arsip aplikasi (bucket S3 yang sudah ada) bila aplikasi tidak menyediakan bucket ekspor sendiri.
 * Key ekspor selalu di bawah {@code exports/}, terpisah dari key arsip; bucket arsip privat, ZIP hanya keluar lewat
 * unduhan oniv.
 */
public class ArchiveBackedExportStorage implements TenantExportStorage {

    private final TenantArchiveStorage archive;

    public ArchiveBackedExportStorage(TenantArchiveStorage archive) {
        this.archive = Objects.requireNonNull(archive, "archive");
    }

    @Override
    public OutputStream create(String key) throws IOException {
        return archive.create(key);
    }

    @Override
    public InputStream open(String key) throws IOException {
        return archive.open(key);
    }

    @Override
    public void list(String prefix, Consumer<String> keys) throws IOException {
        archive.list(prefix, keys);
    }

    @Override
    public void deleteAll(String prefix) throws IOException {
        archive.deleteAll(prefix);
    }
}
