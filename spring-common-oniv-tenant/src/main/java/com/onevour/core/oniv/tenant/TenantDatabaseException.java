package com.onevour.core.oniv.tenant;

/** Kesalahan database tenant dengan kode HTTP yang dikembalikan ke oniv-account (400, 404, 409, 422, 503). */
public class TenantDatabaseException extends RuntimeException {

    private final int status;

    public TenantDatabaseException(int status, String message) {
        super(message);
        this.status = status;
    }

    public TenantDatabaseException(int status, String message, Throwable cause) {
        super(message, cause);
        this.status = status;
    }

    public int getStatus() {
        return status;
    }
}
