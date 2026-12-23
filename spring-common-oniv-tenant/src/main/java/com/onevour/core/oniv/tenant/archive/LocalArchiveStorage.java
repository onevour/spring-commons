package com.onevour.core.oniv.tenant.archive;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** arsip di folder lokal (dev, test); key dicek supaya tidak keluar dari folder induk */
public class LocalArchiveStorage implements TenantArchiveStorage {

    private final Path root;

    public LocalArchiveStorage(Path root) {
        this.root = root.toAbsolutePath().normalize();
    }

    /** folder induk */
    protected Path root() {
        return root;
    }

    private Path resolve(String key) {
        Path path = root.resolve(key).normalize();
        if (!path.startsWith(root)) throw new IllegalArgumentException("key arsip di luar folder: " + key);
        return path;
    }

    @Override
    public OutputStream create(String key) throws IOException {
        Path path = resolve(key);
        Files.createDirectories(path.getParent());
        return Files.newOutputStream(path);
    }

    @Override
    public InputStream open(String key) throws IOException {
        return Files.newInputStream(resolve(key));
    }

    @Override
    public void list(String prefix, Consumer<String> keys) throws IOException {
        Path base = resolve(prefix);
        if (!Files.isDirectory(base)) return;
        try (Stream<Path> paths = Files.walk(base)) {
            paths.filter(Files::isRegularFile).forEach(p -> keys.accept(root.relativize(p).toString().replace('\\', '/')));
        }
    }

    @Override
    public void deleteAll(String prefix) throws IOException {
        Path base = resolve(prefix);
        if (!Files.exists(base)) return;
        try (Stream<Path> paths = Files.walk(base)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }
}
