package com.fulfillment.worker;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class RetryBackoffTest {

    @Test
    void backoffGrowsExponentiallyWithJitterAndCapsAtFiveMinutes() {
        Duration a1 = RetryBackoff.computeDelay(1);
        assertTrue(a1.toMillis() >= 1_600 && a1.toMillis() <= 2_400, "attempt 1: " + a1);

        Duration a2 = RetryBackoff.computeDelay(2);
        assertTrue(a2.toMillis() >= 3_200 && a2.toMillis() <= 4_800, "attempt 2: " + a2);

        Duration a10 = RetryBackoff.computeDelay(10);
        assertTrue(a10.toMillis() <= Duration.ofMinutes(5).toMillis(), "attempt 10 capped: " + a10);
        assertTrue(a10.toMillis() >= 240_000, "attempt 10 lower jitter bound: " + a10);
    }
}
