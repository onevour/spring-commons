package com.onevour.core.oniv.tenant.export;

/**
 * tempat ekspor tidak punya ruang untuk perkiraan ekspor (+ cadangan), atau disk penuh saat menulis. Tidak dicoba lagi
 * otomatis: mencoba lagi hanya mengisi disk lagi; tim Oniv membersihkan / menambah ruang lalu menekan Ulangi.
 */
public class ExportNoSpaceException extends RuntimeException {

    public static final String CODE = "EXPORT_NO_SPACE";

    public ExportNoSpaceException(String detail) {
        super(CODE + ": " + detail);
    }

    public ExportNoSpaceException(String detail, Throwable cause) {
        super(CODE + ": " + detail, cause);
    }
}
