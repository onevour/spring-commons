package com.onevour.core.oniv.tenant.provisioning;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Penampung file purge yang dialirkan {@link TenantSeeder#purgeFiles(javax.sql.DataSource,
 * com.onevour.core.oniv.tenant.RoutedTenant, Consumer)}: disimpan ke antrean per {@link FilePurgeQueue#HOLD_BATCH}, jadi
 * tenant dengan jutaan file tidak pernah dimuat sekaligus ke memori. Tanpa antrean (aplikasi tanpa TenantFileStore),
 * file pertama = 501 sebelum ada baris yang terhapus.
 */
class FileSink implements Consumer<TenantFile> {

    private final String tenantKey;
    private final FilePurgeQueue queue;
    private final long now;
    private final Runnable heartbeat;
    private final List<TenantFile> batch = new ArrayList<>();
    private long seen;

    FileSink(String tenantKey, FilePurgeQueue queue, long now, Runnable heartbeat) {
        this.tenantKey = tenantKey;
        this.queue = queue;
        this.now = now;
        this.heartbeat = heartbeat;
    }

    @Override
    public void accept(TenantFile file) {
        if (file == null) return;
        if (queue == null) {
            throw new com.onevour.core.oniv.tenant.TenantDatabaseException(501, "tenant " + tenantKey
                    + " punya file di luar database, tetapi aplikasi belum menyediakan TenantFileStore");
        }
        seen++;
        batch.add(file);
        if (batch.size() >= FilePurgeQueue.HOLD_BATCH) flush();
    }

    /**
     * simpan sisa batch; dipanggil library setelah seeder selesai
     *
     * @return jumlah file tenant yang dialirkan seeder (yang sudah menunggu dari percobaan sebelumnya ikut dihitung)
     */
    int finish() {
        flush();
        return (int) Math.min(Integer.MAX_VALUE, seen);
    }

    private void flush() {
        if (batch.isEmpty()) return;
        queue.hold(tenantKey, new ArrayList<>(batch), now);
        batch.clear();
        heartbeat.run();
    }
}
