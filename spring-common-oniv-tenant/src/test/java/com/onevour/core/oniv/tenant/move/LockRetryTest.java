package com.onevour.core.oniv.tenant.move;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LockRetryTest {

    private final List<Duration> pauses = new ArrayList<>();

    private final AtomicInteger rollbacks = new AtomicInteger();

    @Test
    void shouldRetryLockTimeoutWithGrowingPauseUntilItSucceeds() throws SQLException {
        AtomicInteger tries = new AtomicInteger();

        LockRetry.run("pasang trigger tabel x", () -> {
            if (tries.incrementAndGet() < 4) throw new SQLException("canceling statement due to lock timeout", "55P03");
        }, rollbacks::incrementAndGet, pauses::add);

        assertEquals(4, tries.get());
        assertEquals(3, rollbacks.get());
        assertEquals(Arrays.asList(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4)), pauses);
    }

    @Test
    void shouldFailAfterLastAttemptWithWhatAndAttemptCount() {
        AtomicInteger tries = new AtomicInteger();

        SQLException error = assertThrows(SQLException.class, () -> LockRetry.run("lepas trigger tabel x", () -> {
            tries.incrementAndGet();
            throw new SQLException("Lock wait timeout exceeded", "HY000", 1205);
        }, rollbacks::incrementAndGet, pauses::add));

        assertEquals(LockRetry.ATTEMPTS, tries.get());
        assertEquals(LockRetry.ATTEMPTS, rollbacks.get());
        assertEquals(LockRetry.ATTEMPTS - 1, pauses.size());
        assertTrue(error.getMessage().startsWith("lepas trigger tabel x menunggu kunci"), error.getMessage());
        assertTrue(error.getMessage().contains("(" + LockRetry.ATTEMPTS + " percobaan)"), error.getMessage());
    }

    @Test
    void shouldNotRetryOtherErrors() {
        SQLException duplicate = new SQLException("duplicate key", "23505");

        SQLException error = assertThrows(SQLException.class, () -> LockRetry.run("salin", () -> {
            throw duplicate;
        }, rollbacks::incrementAndGet, pauses::add));

        assertSame(duplicate, error);
        assertEquals(1, rollbacks.get());
        assertTrue(pauses.isEmpty());
    }

    @Test
    void shouldCapPauseAtEightSeconds() {
        assertEquals(Duration.ofSeconds(8), LockRetry.backoff(4));
        assertEquals(Duration.ofSeconds(8), LockRetry.backoff(40));
    }
}
