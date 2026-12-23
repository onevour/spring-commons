package com.onevour.core.oniv.tenant.export;

import com.onevour.core.oniv.tenant.archive.LocalArchiveStorage;

import java.nio.file.Path;

/** ekspor di folder lokal (dev, test); key dicek supaya tidak keluar dari folder induk */
public class LocalExportStorage extends LocalArchiveStorage implements TenantExportStorage {

    public LocalExportStorage(Path root) {
        super(root);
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
