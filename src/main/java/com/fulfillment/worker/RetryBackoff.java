package com.fulfillment.worker;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Exponential backoff calculator: {@code min(2s * 2^(attempts-1), 5m)} with +/-20% jitter.
 */
public final class RetryBackoff {

    private static final long BASE_MS = 2_000L;
    private static final long MAX_MS = Duration.ofMinutes(5).toMillis();

    private RetryBackoff() {}

    public static Duration computeDelay(int attempts) {
        int exponent = Math.max(0, attempts - 1);
        long rawMs = (long) Math.min(MAX_MS, BASE_MS * Math.pow(2, Math.min(exponent, 10)));
        double jitterFactor = 0.8 + ThreadLocalRandom.current().nextDouble() * 0.4;
        long jitteredMs = Math.max(100L, Math.min(MAX_MS, Math.round(rawMs * jitterFactor)));
        return Duration.ofMillis(jitteredMs);
    }

    public static Instant nextRunAt(int attempts, Instant now) {
        return now.plus(computeDelay(attempts));
    }
}
