package com.onevour.core.oniv.tenant.export;

/**
 * Batas satu ekspor. Nilai dari oniv (atribut paket) menang atas baku aplikasi; null = baku aplikasi
 * ({@code onevour.tenant.export.max-bytes}, {@code onevour.tenant.export.part-bytes}).
 */
public final class ExportOptions {

    /** batas total semua part (byte); <= 0 = tanpa batas */
    private final long maxBytes;

    /** ukuran satu part ZIP sebelum pindah ke part berikutnya (byte); <= 0 = satu file */
    private final long partBytes;

    /** perkiraan ukuran data tenant (byte) dari {@code TenantSizeService}; null = tidak diketahui */
    private final Long estimateBytes;

    /** nama file unduhan di oniv tanpa ".zip" untuk daftar part di manifest; null = nama internal */
    private final String fileName;

    public ExportOptions(long maxBytes, long partBytes, Long estimateBytes) {
        this(maxBytes, partBytes, estimateBytes, null);
    }

    public ExportOptions(long maxBytes, long partBytes, Long estimateBytes, String fileName) {
        this.maxBytes = maxBytes;
        this.partBytes = partBytes;
        this.estimateBytes = estimateBytes;
        this.fileName = fileName;
    }

    public String getFileName() {
        return fileName;
    }

    public long getMaxBytes() {
        return maxBytes;
    }

    public long getPartBytes() {
        return partBytes;
    }

    public Long getEstimateBytes() {
        return estimateBytes;
    }
}
