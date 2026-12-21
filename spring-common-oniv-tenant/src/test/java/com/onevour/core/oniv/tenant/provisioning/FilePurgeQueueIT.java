package com.onevour.core.oniv.tenant.provisioning;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Antrean hapus file di PostgreSQL dan MariaDB sungguhan (DDL sama, FOR UPDATE SKIP LOCKED). URL lewat env
 * FILE_PURGE_IT_PG_URL / FILE_PURGE_IT_MARIADB_URL (jdbc url lengkap dengan user dan password); tanpa env = dilewati.
 */
class FilePurgeQueueIT {

    private static final long NOW = 1_766_311_200_000L;

    static Stream<String> databases() {
        // ** env kosong tetap satu argumen, dilewati lewat assumption (parameterized tanpa argumen = error JUnit)
        return Stream.of("FILE_PURGE_IT_PG_URL", "FILE_PURGE_IT_MARIADB_URL");
    }

    @ParameterizedTest
    @MethodSource("databases")
    void shouldReleaseOnlyPurgedTenantFilesWithoutDuplicates(String url) {
        try (HikariDataSource db = dataSource(url)) {
            // Arrange: dua tenant di database bersama mengantre file; S001 dua kali (purge diulang)
            FilePurgeQueue queue = fresh(db);
            queue.hold("S001", Arrays.asList(file("photo/S001/a.jpg"), file("doc/S001/b.pdf")), NOW);
            queue.hold("S001", Arrays.asList(file("photo/S001/a.jpg"), file("photo/S001/c.jpg")), NOW);
            queue.hold("E002", Arrays.asList(file("photo/E002/a.jpg")), NOW);

            // Act: baris S001 terhapus
            int released = queue.release("S001", NOW);
            List<FilePurgeQueue.Claimed> claimed = queue.claim(100, NOW);

            // Assert: file E002 (purge belum selesai) tidak pernah diklaim worker
            assertThat(released).isEqualTo(3);
            assertThat(claimed).extracting(c -> c.tenantKey).containsOnly("S001");
            assertThat(claimed).extracting(c -> c.file.getKey())
                    .containsExactlyInAnyOrder("photo/S001/a.jpg", "doc/S001/b.pdf", "photo/S001/c.jpg");
            assertThat(queue.pending("S001")).isEqualTo(3);
            assertThat(queue.pending("E002")).isZero();
            assertThat(queue.counts()).containsEntry(FilePurgeQueue.WAITING, 1L).containsEntry(FilePurgeQueue.RUNNING, 3L);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void shouldGiveEachFileToOnlyOneWorkerAtATime(String url) throws Exception {
        try (HikariDataSource db = dataSource(url)) {
            // Arrange: 10 file siap; instance lain sedang mengunci 4 file pertama dalam transaksinya
            FilePurgeQueue queue = fresh(db);
            List<TenantFile> files = new ArrayList<>();
            for (int i = 0; i < 10; i++) files.add(file("photo/S001/" + i + ".jpg"));
            queue.hold("S001", files, NOW);
            queue.release("S001", NOW);
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch finish = new CountDownLatch(1);
            ExecutorService other = Executors.newSingleThreadExecutor();
            Future<Integer> held = other.submit(() -> new TransactionTemplate(new DataSourceTransactionManager(db)).execute(s -> {
                int rows = new JdbcTemplate(db).queryForList("SELECT id FROM " + FilePurgeQueue.TABLE
                        + " ORDER BY id LIMIT 4 FOR UPDATE").size();
                locked.countDown();
                await(finish);
                return rows;
            }));
            locked.await(10, TimeUnit.SECONDS);

            // Act: worker ini mengklaim sementara 4 baris terkunci
            List<FilePurgeQueue.Claimed> mine = queue.claim(100, NOW);
            finish.countDown();
            held.get(10, TimeUnit.SECONDS);
            other.shutdown();

            // Assert: baris terkunci dilewati, bukan ditunggu atau diklaim dua kali
            assertThat(mine).hasSize(6);
            assertThat(queue.claim(100, NOW)).hasSize(4);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void shouldRetryLaterAndStopAfterFailure(String url) {
        try (HikariDataSource db = dataSource(url)) {
            // Arrange
            FilePurgeQueue queue = fresh(db);
            queue.hold("S001", Arrays.asList(file("photo/S001/a.jpg"), file("photo/S001/b.jpg")), NOW);
            queue.release("S001", NOW);
            List<FilePurgeQueue.Claimed> claimed = queue.claim(100, NOW);

            // Act: satu diulang 30 detik lagi, satu gagal permanen
            queue.retry(claimed.get(0).id, 1, "503", NOW + 30_000, NOW);
            queue.failed(claimed.get(1).id, 10, "access denied", NOW);

            // Assert
            assertThat(queue.claim(100, NOW + 29_000)).isEmpty();
            assertThat(queue.claim(100, NOW + 30_000)).hasSize(1);
            assertThat(queue.counts()).containsEntry(FilePurgeQueue.FAILED, 1L);
        }
    }

    private static String env(String name) {
        String value = System.getenv(name);
        return value == null ? "" : value;
    }

    private static FilePurgeQueue fresh(HikariDataSource db) {
        FilePurgeQueue queue = new FilePurgeQueue(db);
        new JdbcTemplate(db).update("DELETE FROM " + FilePurgeQueue.TABLE);
        return queue;
    }

    private static TenantFile file(String key) {
        return new TenantFile("s3", key);
    }

    private static HikariDataSource dataSource(String source) {
        // ** argumen = nama env, supaya kredensial di URL tidak tercetak di nama test
        String url = env(source);
        assumeTrue(!url.isEmpty(), source + " tidak diisi");
        HikariDataSource db = new HikariDataSource();
        db.setJdbcUrl(url);
        db.setMaximumPoolSize(4);
        return db;
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
