package com.onevour.core.registry;

/**
 * panggilan registry gagal. status 0 = registry tidak terjangkau (jaringan / timeout), selain itu kode HTTP dengan
 * errorCode dari errors.code (NOT_FOUND, DUPLICATE_DATA, INVALID_STATUS, ...) bila ada
 */
public class RegistryException extends RuntimeException {

    public static final int UNAVAILABLE = 0;

    private final int status;

    private final String errorCode;

    private final String traceId;

    public RegistryException(int status, String errorCode, String message, String traceId) {
        super(message);
        this.status = status;
        this.errorCode = errorCode;
        this.traceId = traceId;
    }

    public RegistryException(String message, Throwable cause) {
        super(message, cause);
        this.status = UNAVAILABLE;
        this.errorCode = null;
        this.traceId = null;
    }

    public int getStatus() {
        return status;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public String getTraceId() {
        return traceId;
    }

    public boolean isUnavailable() {
        return status == UNAVAILABLE;
    }

    public boolean isNotFound() {
        return status == 404;
    }

    public boolean isConflict() {
        return status == 409;
    }
}
