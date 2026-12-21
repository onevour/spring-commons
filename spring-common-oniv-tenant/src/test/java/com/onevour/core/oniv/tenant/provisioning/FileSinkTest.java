package com.onevour.core.oniv.tenant.provisioning;

import com.onevour.core.oniv.tenant.TenantDatabaseException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/** file purge dialirkan ke antrean per 1.000, tidak pernah dikumpulkan semua */
class FileSinkTest {

    @Test
    void shouldHoldFilesInBatchesOfOneThousand() {
        // Arrange
        FilePurgeQueue queue = mock(FilePurgeQueue.class);
        List<Integer> batches = new ArrayList<>();
        doAnswer(i -> {
            batches.add(((Collection<?>) i.getArgument(1)).size());
            return 0;
        }).when(queue).hold(anyString(), org.mockito.ArgumentMatchers.anyCollection(), anyLong());
        int[] heartbeats = {0};
        FileSink sink = new FileSink("S001", queue, 1L, () -> heartbeats[0]++);

        // Act
        for (int i = 0; i < 2_500; i++) sink.accept(new TenantFile("s3", "photo/" + i + ".jpg"));
        int queued = sink.finish();

        // Assert
        assertThat(batches).containsExactly(1_000, 1_000, 500);
        assertThat(queued).isEqualTo(2_500);
        assertThat(heartbeats[0]).isEqualTo(3);
    }

    @Test
    void shouldRefuseFirstFileWhenAppHasNoFileStore() {
        // Arrange
        FileSink sink = new FileSink("S001", null, 1L, () -> {
        });

        // Act
        Throwable refused = catchThrowable(() -> sink.accept(new TenantFile("s3", "photo/a.jpg")));

        // Assert
        assertThat(((TenantDatabaseException) refused).getStatus()).isEqualTo(501);
    }
}
