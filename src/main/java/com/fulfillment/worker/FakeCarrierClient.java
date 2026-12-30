package com.fulfillment.worker;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.stereotype.Component;

/**
 * In-process fake shipping carrier with deterministic idempotency by key (job ID)
 * and a runtime failure toggle for testing retries and dead-letter queues.
 */
@Component
public class FakeCarrierClient {

    private final AtomicBoolean failMode = new AtomicBoolean(false);
    private final Map<String, ShippingLabel> idempotencyStore = new ConcurrentHashMap<>();

    public void setFailMode(boolean fail) {
        failMode.set(fail);
    }

    public boolean isFailMode() {
        return failMode.get();
    }

    public ShippingLabel createLabel(String idempotencyKey, String orderId) {
        if (failMode.get()) {
            throw new CarrierException("Fake carrier simulated outage for job " + idempotencyKey);
        }
        return idempotencyStore.computeIfAbsent(idempotencyKey, key -> {
            String shortId = key.replace("-", "").substring(0, Math.min(12, key.replace("-", "").length())).toUpperCase();
            String tracking = "DEMO-TRK-" + shortId;
            return new ShippingLabel("DemoExpress", tracking, "https://labels.local/" + tracking + ".pdf");
        });
    }

    public record ShippingLabel(String carrier, String trackingNumber, String labelUrl) {}

    public static class CarrierException extends RuntimeException {
        public CarrierException(String message) {
            super(message);
        }
    }
}
