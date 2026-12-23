package com.onevour.core.oniv.tenant.export;

import java.time.Duration;

/**
 * ekspor berjalan lebih lama dari {@code onevour.tenant.export.max-duration} (baku 3 jam): dihentikan supaya tenant lain
 * di antrean aplikasi tidak menunggu tanpa batas. Tidak dicoba lagi otomatis: tim Oniv menaikkan batas, memecah part,
 * atau mengekspor khusus.
 */
public class ExportTimeoutException extends RuntimeException {

    public static final String CODE = "EXPORT_TIMEOUT";

    public ExportTimeoutException(Duration limit) {
        super(CODE + ": ekspor melewati batas waktu " + limit.toMinutes() + " menit; hubungi tim Oniv untuk ekspor khusus");
    }
}
