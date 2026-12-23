package com.onevour.core.oniv.tenant.export;

/**
 * ekspor melewati batas ukuran {@code onevour.tenant.export.max-bytes} (baku 2 GB), dari perkiraan ukuran tenant
 * sebelum mulai atau dari ZIP yang sedang ditulis. Tidak dicoba lagi: tim Oniv menaikkan batas atau mengekspor khusus.
 */
public class ExportTooLargeException extends RuntimeException {

    public static final String CODE = "EXPORT_TOO_LARGE";

    public ExportTooLargeException(long maxBytes, Long estimatedBytes) {
        super(CODE + ": " + (estimatedBytes == null ? "file ekspor melewati" : "perkiraan data " + gb(estimatedBytes) + " melewati")
                + " batas ekspor " + gb(maxBytes) + "; hubungi tim Oniv untuk ekspor khusus");
    }

    static String gb(long bytes) {
        return String.format(java.util.Locale.ROOT, "%.1f GB", bytes / 1024.0 / 1024 / 1024);
    }
}
