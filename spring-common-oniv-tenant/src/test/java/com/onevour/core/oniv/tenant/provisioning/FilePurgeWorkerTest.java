package com.onevour.core.oniv.tenant.provisioning;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** worker hapus file tenant setelah purge: selesai, ulang dengan jeda, FAILED setelah batas percobaan */
class FilePurgeWorkerTest {

    private static final long NOW = Instant.parse("2026-12-21T10:00:00Z").toEpochMilli();

    private final FilePurgeQueue queue = mock(FilePurgeQueue.class);
    private final TenantFileStore store = mock(TenantFileStore.class);
    private final FilePurgeWorker worker = new FilePurgeWorker(queue, store, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC));

    private final TenantFile photo = new TenantFile("s3", "photo/S001/a.jpg");
    private final TenantFile document = new TenantFile("s3", "doc/S001/b.pdf");

    @Test
    void shouldDeleteEveryClaimedFileAndContinueAfterOneFails() throws Exception {
        // Arrange: foto gagal (storage sibuk), dokumen berhasil
        when(queue.claim(FilePurgeWorker.BATCH, NOW)).thenReturn(Arrays.asList(
                new FilePurgeQueue.Claimed("1", "S001", photo, 0),
                new FilePurgeQueue.Claimed("2", "S001", document, 0)), Collections.emptyList());
        doThrow(new IllegalStateException("503 slow down")).when(store).delete(photo);

        // Act
        int deleted = worker.drain();

        // Assert
        assertThat(deleted).isEqualTo(1);
        verify(store).delete(document);
        verify(queue).done("2", 1, NOW);
        verify(queue).retry("1", 1, "503 slow down", NOW + Duration.ofSeconds(30).toMillis(), NOW);
    }

    @Test
    void shouldCopyFileIntoArchiveBeforeDeletingIt() throws Exception {
        // Arrange: purge prod, file harus masuk arsip dulu
        com.onevour.core.oniv.tenant.archive.TenantArchiver archiver = mock(com.onevour.core.oniv.tenant.archive.TenantArchiver.class);
        FilePurgeWorker archiving = new FilePurgeWorker(queue, store, Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC), archiver);
        java.io.ByteArrayOutputStream copy = new java.io.ByteArrayOutputStream();
        when(queue.claim(FilePurgeWorker.BATCH, NOW)).thenReturn(
                Collections.singletonList(new FilePurgeQueue.Claimed("1", "S001", photo, 0, "S001-20261221T100000Z")),
                Collections.emptyList());
        when(store.open(photo)).thenReturn(new java.io.ByteArrayInputStream("foto".getBytes()));
        when(archiver.fileOutput("S001-20261221T100000Z", photo)).thenReturn(copy);

        // Act
        archiving.drain();

        // Assert
        org.mockito.InOrder order = org.mockito.Mockito.inOrder(archiver, store, queue);
        order.verify(archiver).fileArchived("S001-20261221T100000Z");
        order.verify(store).delete(photo);
        order.verify(queue).done("1", 1, NOW);
        assertThat(copy.toString()).isEqualTo("foto");
    }

    @Test
    void shouldKeepFileWhenItMustBeArchivedButArchiveIsOff() throws Exception {
        // Arrange: antrean menandai arsip, instance ini tanpa arsip
        when(queue.claim(FilePurgeWorker.BATCH, NOW)).thenReturn(
                Collections.singletonList(new FilePurgeQueue.Claimed("1", "S001", photo, 0, "S001-20261221T100000Z")),
                Collections.emptyList());

        // Act
        worker.drain();

        // Assert
        verify(store, never()).delete(photo);
        verify(queue).retry(eq("1"), eq(1), org.mockito.ArgumentMatchers.contains("arsip tidak aktif"), anyLong(), eq(NOW));
    }

    @Test
    void shouldMarkFailedWithLastErrorAfterMaxAttempts() throws Exception {
        // Arrange: percobaan terakhir
        when(queue.claim(FilePurgeWorker.BATCH, NOW)).thenReturn(
                Collections.singletonList(new FilePurgeQueue.Claimed("1", "S001", photo, FilePurgeWorker.MAX_ATTEMPTS - 1)),
                Collections.emptyList());
        doThrow(new IllegalStateException("access denied")).when(store).delete(photo);

        // Act
        worker.drain();

        // Assert
        verify(queue).failed("1", FilePurgeWorker.MAX_ATTEMPTS, "access denied", NOW);
        verify(queue, never()).retry(anyString(), anyInt(), anyString(), anyLong(), anyLong());
    }

    @Test
    void shouldReclaimStaleRunningFilesBeforeClaiming() {
        // Arrange
        when(queue.claim(FilePurgeWorker.BATCH, NOW)).thenReturn(Collections.emptyList());

        // Act
        worker.drain();

        // Assert: RUNNING lebih dari 10 menit = instance mati di tengah
        verify(queue).reclaim(NOW - Duration.ofMinutes(10).toMillis(), NOW);
    }

    @Test
    void shouldKeepRunningWhenQueueCannotBeRead() {
        // Arrange: database utama tidak bisa dihubungi
        when(queue.claim(eq(FilePurgeWorker.BATCH), anyLong())).thenThrow(new IllegalStateException("connection refused"));

        // Act + Assert: scheduler tidak boleh berhenti karena exception
        worker.run();
    }

    @Test
    void shouldDoubleBackoffUpToOneHour() {
        assertThat(FilePurgeWorker.backoff(1)).isEqualTo(Duration.ofSeconds(30));
        assertThat(FilePurgeWorker.backoff(2)).isEqualTo(Duration.ofMinutes(1));
        assertThat(FilePurgeWorker.backoff(4)).isEqualTo(Duration.ofMinutes(4));
        assertThat(FilePurgeWorker.backoff(8)).isEqualTo(Duration.ofHours(1));
        assertThat(FilePurgeWorker.backoff(30)).isEqualTo(Duration.ofHours(1));
    }
}
