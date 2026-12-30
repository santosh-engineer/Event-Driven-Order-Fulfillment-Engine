package com.fulfillment.worker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * In-process fake notification & refund client. No external emails, SMS, or gateways.
 */
@Component
public class FakeNotificationClient {

    private static final Logger log = LoggerFactory.getLogger(FakeNotificationClient.class);

    public void sendOrderPaidNotification(String idempotencyKey, String orderId) {
        log.info("[FAKE_NOTIFY] key={} orderId={} message='Payment confirmed; preparing shipment'",
            idempotencyKey, orderId);
    }

    public void sendRefundRequest(String idempotencyKey, String orderId) {
        log.info("[FAKE_REFUND] key={} orderId={} message='Refund queued for late payment after cancel'",
            idempotencyKey, orderId);
    }
}
