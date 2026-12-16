package com.onevour.core.oniv.tenant.move;

import java.util.List;
import java.util.Optional;

/** Penyimpanan tahap pindah DB (tabel oniv_tenant_move di database utama). */
public interface MoveStore {

    Optional<MoveRecord> find(String tenantKey);

    List<MoveRecord> running();

    void save(MoveRecord record);
}
