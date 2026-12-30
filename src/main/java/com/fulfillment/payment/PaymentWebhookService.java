package com.fulfillment.payment;

import com.fulfillment.audit.OrderEventLogRepository;
import com.fulfillment.domain.ConflictException;
import com.fulfillment.domain.HashingAndJson;
import com.fulfillment.domain.OrderStateTransitioner;
import com.fulfillment.domain.OrderStatus;
import com.fulfillment.domain.UnprocessableEntityException;
import com.fulfillment.inventory.InventoryRepository;
import com.fulfillment.order.OrderLifecycleService;
import com.fulfillment.order.OrderRecord;
import com.fulfillment.order.OrderRepository;
import com.fulfillment.worker.JobRecord;
import com.fulfillment.worker.JobRepository;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PaymentWebhookService {

    private final OrderRepository orderRepository;
    private final OrderLifecycleService lifecycleService;
    private final InventoryRepository inventoryRepository;
    private final PaymentEventRepository paymentEventRepository;
    private final OrderStateTransitioner stateTransitioner;
    private final OrderEventLogRepository eventLogRepository;
    private final JobRepository jobRepository;
    private final TransactionTemplate tx;
    private final int lockTimeoutMs;

    public PaymentWebhookService(
            OrderRepository orderRepository,
            OrderLifecycleService lifecycleService,
            InventoryRepository inventoryRepository,
            PaymentEventRepository paymentEventRepository,
            OrderStateTransitioner stateTransitioner,
            OrderEventLogRepository eventLogRepository,
            JobRepository jobRepository,
            TransactionTemplate tx,
            @Value("${app.order.lock-timeout-ms:2000}") int lockTimeoutMs) {
        this.orderRepository = orderRepository;
        this.lifecycleService = lifecycleService;
        this.inventoryRepository = inventoryRepository;
        this.paymentEventRepository = paymentEventRepository;
        this.stateTransitioner = stateTransitioner;
        this.eventLogRepository = eventLogRepository;
        this.jobRepository = jobRepository;
        this.tx = tx;
        this.lockTimeoutMs = lockTimeoutMs;
    }

    public WebhookResponse processVerifiedWebhook(PaymentWebhookPayload payload, byte[] rawBody) {
        if (payload.provider() == null || payload.provider().isBlank()
                || payload.eventId() == null || payload.eventId().isBlank()
                || payload.eventType() == null || payload.eventType().isBlank()
                || payload.paymentRef() == null || payload.paymentRef().isBlank()) {
            throw new UnprocessableEntityException("invalid-webhook", "Missing required webhook fields");
        }
        String rawJson = new String(rawBody, StandardCharsets.UTF_8);
        String payloadHash = HashingAndJson.sha256Hex(rawBody);

        return tx.execute(status -> {
            orderRepository.setLocalLockTimeout(lockTimeoutMs);

            // 1. Find order by paymentRef (422 if unknown, nothing persisted).
            OrderRecord found = orderRepository.findByPaymentRef(payload.paymentRef())
                .orElseThrow(() -> new UnprocessableEntityException(
                    "unknown-payment-ref", "Unknown paymentRef: " + payload.paymentRef()
                ));

            // 2. Lock the order row FIRST.
            OrderRecord order = orderRepository.lockById(found.id())
                .orElseThrow(() -> new UnprocessableEntityException(
                    "unknown-payment-ref", "Order disappeared for paymentRef: " + payload.paymentRef()
                ));

            // 3. Idempotent insert into payment_events.
            boolean inserted = paymentEventRepository.tryInsert(
                payload.provider(),
                payload.eventId(),
                order.id(),
                payload.eventType(),
                rawJson,
                payloadHash,
                "PROCESSING"
            );
            if (!inserted) {
                Optional<PaymentEventRepository.PaymentEventRecord> existing =
                    paymentEventRepository.find(payload.provider(), payload.eventId());
                if (existing.isPresent() && !existing.get().payloadHash().equals(payloadHash)) {
                    throw new ConflictException(
                        "Webhook eventId " + payload.eventId() + " was already received with a different payload"
                    );
                }
                return new WebhookResponse("DUPLICATE", order.id(), order.status().name());
            }

            // 4. Verify amount and currency; throwing rolls back payment_events insert too.
            if (payload.amountPaise() != order.totalPaise()) {
                throw new UnprocessableEntityException(
                    "amount-mismatch",
                    "Webhook amount " + payload.amountPaise() + " does not match order total " + order.totalPaise()
                );
            }
            if (!"INR".equalsIgnoreCase(payload.currency())) {
                throw new UnprocessableEntityException(
                    "currency-mismatch",
                    "Unsupported currency: " + payload.currency() + " (expected INR)"
                );
            }

            // 5. Apply event according to current order state.
            String outcome = switch (payload.eventType()) {
                case "payment.succeeded" -> applyPaymentSucceeded(order, payload);
                case "payment.failed" -> applyPaymentFailed(order, payload);
                default -> throw new UnprocessableEntityException(
                    "unsupported-event-type", "Unsupported eventType: " + payload.eventType()
                );
            };

            paymentEventRepository.updateOutcome(payload.provider(), payload.eventId(), outcome);
            OrderRecord latest = orderRepository.findById(order.id()).orElse(order);
            return new WebhookResponse(outcome, latest.id(), latest.status().name());
        });
    }

    private String applyPaymentSucceeded(OrderRecord order, PaymentWebhookPayload payload) {
        if (order.status() == OrderStatus.PAYMENT_PENDING) {
            stateTransitioner.transitionOrThrow(
                order.id(),
                OrderStatus.PAYMENT_PENDING,
                OrderStatus.PAID,
                "PAYMENT_SUCCEEDED",
                payload.provider(),
                HashingAndJson.jsonObject(Map.of(
                    "eventId", payload.eventId(),
                    "paymentRef", payload.paymentRef(),
                    "amountPaise", payload.amountPaise()
                )),
                null
            );
            inventoryRepository.updateReservationStatus(order.id(), "ACTIVE", "CONFIRMED");
            jobRepository.enqueueJobWithOutbox(order.id(), JobRecord.JobType.CREATE_SHIPPING_LABEL);
            jobRepository.enqueueJobWithOutbox(order.id(), JobRecord.JobType.SEND_NOTIFICATION);
            return "APPLIED_PAID";
        }
        if (order.status() == OrderStatus.CANCELLED) {
            // Success arrived after cancellation: keep CANCELLED and enqueue REFUND_PAYMENT.
            jobRepository.enqueueJobWithOutbox(order.id(), JobRecord.JobType.REFUND_PAYMENT);
            eventLogRepository.append(
                order.id(),
                "PAYMENT_SUCCEEDED_AFTER_CANCEL",
                OrderStatus.CANCELLED,
                OrderStatus.CANCELLED,
                payload.provider(),
                HashingAndJson.jsonObject(Map.of(
                    "eventId", payload.eventId(),
                    "paymentRef", payload.paymentRef(),
                    "action", "QUEUED_REFUND"
                ))
            );
            return "QUEUED_REFUND";
        }
        return "IGNORED_" + order.status().name();
    }

    private String applyPaymentFailed(OrderRecord order, PaymentWebhookPayload payload) {
        if (order.status() == OrderStatus.PAYMENT_PENDING) {
            lifecycleService.releaseActiveReservationsAndTransition(
                order,
                OrderStatus.FAILED,
                "PAYMENT_FAILED",
                payload.provider(),
                "PAYMENT_DECLINED"
            );
            return "APPLIED_FAILED";
        }
        return "IGNORED_" + order.status().name();
    }

    public record WebhookResponse(String outcome, java.util.UUID orderId, String orderStatus) {}
}
