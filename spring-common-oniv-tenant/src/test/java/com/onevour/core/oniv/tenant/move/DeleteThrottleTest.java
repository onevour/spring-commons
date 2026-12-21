package com.onevour.core.oniv.tenant.move;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** ukuran batch hapus menyesuaikan beban database */
class DeleteThrottleTest {

    private final List<Duration> pauses = new ArrayList<>();
    private final DeleteThrottle throttle = new DeleteThrottle(500, 5_000, Duration.ofMillis(100), Duration.ofSeconds(2), pauses::add);

    @Test
    void shouldHalveBatchWhenSlowAndGrowBackWhenFast() throws InterruptedException {
        // Arrange: mulai di ukuran terbesar
        assertThat(throttle.batch()).isEqualTo(5_000);

        // Act + Assert: lambat dua kali = 2.500 lalu 1.250
        throttle.after(Duration.ofSeconds(3));
        assertThat(throttle.batch()).isEqualTo(2_500);
        throttle.after(Duration.ofSeconds(3));
        assertThat(throttle.batch()).isEqualTo(1_250);
        // cepat (di bawah seperempat batas lambat) = naik dua kali lipat, tidak melewati maksimum
        throttle.after(Duration.ofMillis(100));
        throttle.after(Duration.ofMillis(100));
        throttle.after(Duration.ofMillis(100));
        assertThat(throttle.batch()).isEqualTo(5_000);
        assertThat(pauses).hasSize(5).allMatch(p -> p.equals(Duration.ofMillis(100)));
    }

    @Test
    void shouldStopShrinkingAtMinimumBatch() {
        // Act: batas waktu berulang
        int shrinks = 0;
        while (throttle.shrink()) shrinks++;

        // Assert: 5.000 → 2.500 → 1.250 → 625 → 500, lalu menyerah
        assertThat(shrinks).isEqualTo(4);
        assertThat(throttle.batch()).isEqualTo(500);
    }
}
