package com.onevour.core.oniv.tenant.export;

import com.onevour.core.oniv.tenant.archive.LocalArchiveStorage;

import java.nio.file.Path;

/** ekspor di folder lokal (dev, test); key dicek supaya tidak keluar dari folder induk */
public class LocalExportStorage extends LocalArchiveStorage implements TenantExportStorage {

    public LocalExportStorage(Path root) {
        super(root);
    }

    @Override
    public long size(String key) throws java.io.IOException {
        java.nio.file.Path path = root().resolve(key).normalize();
        if (!path.startsWith(root())) throw new IllegalArgumentException("key ekspor di luar folder: " + key);
        return java.nio.file.Files.size(path);
    }

    @Override
    public java.io.InputStream open(String key, long offset) throws java.io.IOException {
        java.nio.file.Path path = root().resolve(key).normalize();
        if (!path.startsWith(root())) throw new IllegalArgumentException("key ekspor di luar folder: " + key);
        java.nio.channels.SeekableByteChannel channel = java.nio.file.Files.newByteChannel(path);
        channel.position(offset);
        return java.nio.channels.Channels.newInputStream(channel);
    }

    /** ruang kosong disk folder ekspor (folder dibuat bila belum ada) */
    @Override
    public long usableBytes() {
        try {
            java.nio.file.Files.createDirectories(root());
            return java.nio.file.Files.getFileStore(root()).getUsableSpace();
        } catch (java.io.IOException e) {
            return -1;
        }
    }
}
