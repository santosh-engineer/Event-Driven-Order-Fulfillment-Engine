package com.fulfillment.config;

import java.time.Duration;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Simple in-memory per-client token-bucket rate limiter for order creation.
 * Zero external dependencies and zero Redis command overhead on free tiers.
 */
@Component
public class OrderRateLimiter {

    private final double capacity;
    private final double refillPerNano;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public OrderRateLimiter(
            @Value("${app.rate-limit.orders-per-minute:120}") int ordersPerMinute) {
        if (ordersPerMinute <= 0) {
            throw new IllegalArgumentException("ordersPerMinute must be > 0");
        }
        this.capacity = ordersPerMinute;
        this.refillPerNano = (double) ordersPerMinute / Duration.ofMinutes(1).toNanos();
    }

    public boolean tryConsume(String clientKey) {
        if (buckets.size() > 10_000) {
            buckets.clear();
        }
        long now = System.nanoTime();
        Bucket bucket = buckets.computeIfAbsent(clientKey, k -> new Bucket(capacity, now));
        synchronized (bucket) {
            long elapsed = Math.max(0L, now - bucket.lastRefillNanos);
            bucket.tokens = Math.min(capacity, bucket.tokens + elapsed * refillPerNano);
            bucket.lastRefillNanos = now;
            if (bucket.tokens >= 1.0) {
                bucket.tokens -= 1.0;
                return true;
            }
            return false;
        }
    }

    private static final class Bucket {
        double tokens;
        long lastRefillNanos;

        Bucket(double tokens, long lastRefillNanos) {
            this.tokens = tokens;
            this.lastRefillNanos = lastRefillNanos;
        }
    }
}
