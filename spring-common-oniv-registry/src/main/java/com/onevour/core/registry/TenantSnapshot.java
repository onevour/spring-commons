package com.onevour.core.registry;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.onevour.core.registry.model.RegistryTenant;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * salinan terakhir cache tenant di file lokal, supaya aplikasi tetap bisa start saat registry tidak terjangkau. Isinya
 * hanya alamat database (host, port, nama), tanpa kredensial. Ditulis ke file sementara lalu dipindah (atomic).
 */
@Slf4j
public class TenantSnapshot {

    private final Path file;

    private final String application;

    private final ObjectMapper mapper = RegistryClient.mapper();

    public TenantSnapshot(Path file, String application) {
        this.file = file;
        this.application = application;
    }

    public Path getFile() {
        return file;
    }

    /** kosong bila file belum ada, rusak, atau milik aplikasi lain */
    public Optional<Content> read() {
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            Content content = mapper.readValue(file.toFile(), Content.class);
            if (!application.equals(content.getApplication())) {
                log.warn("snapshot registry {} milik aplikasi {}, bukan {}: diabaikan", file, content.getApplication(), application);
                return Optional.empty();
            }
            return Optional.of(content);
        } catch (IOException e) {
            log.warn("snapshot registry {} tidak terbaca: {}", file, e.getMessage());
            return Optional.empty();
        }
    }

    /** gagal tulis hanya di-log; cache di memori tetap dipakai */
    public void write(Collection<RegistryTenant> tenants, long watermark) {
        Content content = new Content();
        content.setApplication(application);
        content.setSavedAt(System.currentTimeMillis());
        content.setWatermark(watermark);
        content.setTenants(new ArrayList<>(tenants));
        Path parent = file.toAbsolutePath().getParent();
        try {
            if (Objects.nonNull(parent)) {
                Files.createDirectories(parent);
            }
            Path temp = Files.createTempFile(parent, file.getFileName().toString(), ".tmp");
            mapper.writeValue(temp.toFile(), content);
            move(temp);
        } catch (IOException e) {
            log.warn("snapshot registry {} gagal ditulis: {}", file, e.getMessage());
        }
    }

    private void move(Path temp) throws IOException {
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * isi file snapshot
     */
    @Data
    @NoArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Content {

        private String application;

        /** epoch millis saat ditulis */
        private long savedAt;

        /** modified_date terbesar yang sudah diterima */
        private long watermark;

        private List<RegistryTenant> tenants = new ArrayList<>();
    }
}
