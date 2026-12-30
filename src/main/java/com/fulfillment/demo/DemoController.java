package com.fulfillment.demo;

import com.fulfillment.domain.ConflictException;
import com.fulfillment.domain.HashingAndJson;
import com.fulfillment.domain.ResourceNotFoundException;
import com.fulfillment.inventory.InventoryRepository;
import com.fulfillment.order.OrderRecord;
import com.fulfillment.order.OrderRepository;
import com.fulfillment.payment.HmacWebhookVerifier;
import com.fulfillment.payment.PaymentWebhookPayload;
import com.fulfillment.payment.PaymentWebhookService;
import com.fulfillment.worker.FakeCarrierClient;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Protected demo controls (Basic Auth) for triggering fake webhooks, toggling
 * carrier failures, and restocking SKUs without any real external gateways.
 */
@RestController
@RequestMapping("/api/v1/demo")
public class DemoController {

    private final OrderRepository orderRepository;
    private final PaymentWebhookService webhookService;
    private final HmacWebhookVerifier hmacVerifier;
    private final FakeCarrierClient carrierClient;
    private final InventoryRepository inventoryRepository;
    private final Map<UUID, StoredDemoWebhook> lastDemoWebhooks = new ConcurrentHashMap<>();

    public DemoController(
            OrderRepository orderRepository,
            PaymentWebhookService webhookService,
            HmacWebhookVerifier hmacVerifier,
            FakeCarrierClient carrierClient,
            InventoryRepository inventoryRepository) {
        this.orderRepository = orderRepository;
        this.webhookService = webhookService;
        this.hmacVerifier = hmacVerifier;
        this.carrierClient = carrierClient;
        this.inventoryRepository = inventoryRepository;
    }

    @PostMapping("/orders/{id}/webhook/succeed")
    public PaymentWebhookService.WebhookResponse sendSuccessWebhook(@PathVariable UUID id) {
        return sendWebhook(id, "payment.succeeded", "evt_demo_" + UUID.randomUUID());
    }

    @PostMapping("/orders/{id}/webhook/fail")
    public PaymentWebhookService.WebhookResponse sendFailWebhook(@PathVariable UUID id) {
        return sendWebhook(id, "payment.failed", "evt_demo_" + UUID.randomUUID());
    }

    @PostMapping("/orders/{id}/webhook/duplicate")
    public PaymentWebhookService.WebhookResponse sendDuplicateWebhook(@PathVariable UUID id) {
        StoredDemoWebhook stored = lastDemoWebhooks.get(id);
        if (stored == null) {
            throw new ConflictException("Order " + id + " has no prior demo webhook to duplicate");
        }
        return webhookService.processVerifiedWebhook(stored.payload(), stored.rawBytes());
    }

    @GetMapping("/carrier")
    public Map<String, Object> getCarrierState() {
        return Map.of("failMode", carrierClient.isFailMode());
    }

    @PostMapping("/carrier")
    public Map<String, Object> setCarrierState(@RequestBody CarrierToggleRequest request) {
        carrierClient.setFailMode(request.fail());
        return Map.of("failMode", carrierClient.isFailMode());
    }

    @PostMapping("/restock")
    public Map<String, Object> restock(@RequestBody RestockRequest request) {
        if (request.sku() == null || request.sku().isBlank() || request.quantity() <= 0) {
            throw new IllegalArgumentException("sku and positive quantity are required");
        }
        inventoryRepository.restock(request.sku().trim(), request.quantity());
        return Map.of("sku", request.sku().trim(), "added", request.quantity());
    }

    private PaymentWebhookService.WebhookResponse sendWebhook(UUID orderId, String eventType, String eventId) {
        OrderRecord order = orderRepository.findById(orderId)
            .orElseThrow(() -> new ResourceNotFoundException("Order not found: " + orderId));
        if (order.paymentRef() == null) {
            throw new ConflictException("Order " + orderId + " has not started payment yet");
        }
        String rawJson = HashingAndJson.jsonObject(Map.of(
            "provider", "fake-pay",
            "eventId", eventId,
            "eventType", eventType,
            "paymentRef", order.paymentRef(),
            "amountPaise", order.totalPaise(),
            "currency", "INR"
        ));
        byte[] raw = rawJson.getBytes(StandardCharsets.UTF_8);
        String ts = String.valueOf(Instant.now().getEpochSecond());
        String sig = hmacVerifier.computeSignatureHex(ts, raw);
        var check = hmacVerifier.verify(ts, sig, raw);
        if (check != HmacWebhookVerifier.VerificationResult.VALID) {
            throw new IllegalStateException("Internal HMAC self-check failed: " + check);
        }
        PaymentWebhookPayload payload = new PaymentWebhookPayload(
            "fake-pay", eventId, eventType, order.paymentRef(), order.totalPaise(), "INR"
        );
        lastDemoWebhooks.put(orderId, new StoredDemoWebhook(payload, raw));
        return webhookService.processVerifiedWebhook(payload, raw);
    }

    private record StoredDemoWebhook(PaymentWebhookPayload payload, byte[] rawBytes) {}
    public record CarrierToggleRequest(boolean fail) {}
    public record RestockRequest(String sku, int quantity) {}
}
