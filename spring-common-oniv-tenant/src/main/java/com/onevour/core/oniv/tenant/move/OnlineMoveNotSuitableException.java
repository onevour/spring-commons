package com.onevour.core.oniv.tenant.move;

import com.onevour.core.oniv.tenant.TenantDatabaseException;

/**
 * 409 ONLINE_MOVE_NOT_SUITABLE: tenant tidak cocok pindah online karena salin utuh saat cutover terlalu besar
 * ({@link FullCopyEstimate}). Tidak ada trigger dan salinan tujuan yang dibuat; oniv-account menawarkan pindah biasa
 * (maintenance) atau aplikasi menambah primary key.
 */
public class OnlineMoveNotSuitableException extends TenantDatabaseException {

    public static final String ERROR = "ONLINE_MOVE_NOT_SUITABLE";

    private final transient FullCopyEstimate estimate;

    public OnlineMoveNotSuitableException(FullCopyEstimate estimate) {
        super(409, estimate.message());
        this.estimate = estimate;
    }

    public FullCopyEstimate getEstimate() {
        return estimate;
    }
}
