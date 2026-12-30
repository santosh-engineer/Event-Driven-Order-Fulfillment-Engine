package com.fulfillment.order;

import com.fulfillment.audit.OrderEventLogEntry;
import com.fulfillment.audit.OrderEventLogRepository;
import com.fulfillment.config.OrderRateLimiter;
import com.fulfillment.domain.OrderStatus;
import com.fulfillment.domain.ResourceNotFoundException;
import com.fulfillment.domain.TooManyRequestsException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/orders")
public class OrderController {

    private final OrderService orderService;
    private final OrderRepository orderRepository;
    private final OrderEventLogRepository eventLogRepository;
    private final OrderRateLimiter rateLimiter;

    public OrderController(
            OrderService orderService,
            OrderRepository orderRepository,
            OrderEventLogRepository eventLogRepository,
            OrderRateLimiter rateLimiter) {
        this.orderService = orderService;
        this.orderRepository = orderRepository;
        this.eventLogRepository = eventLogRepository;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping
    public ResponseEntity<?> createOrder(
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request,
            HttpServletRequest servletRequest) {
        String clientKey = resolveClientKey(servletRequest);
        if (!rateLimiter.tryConsume(clientKey)) {
            throw new TooManyRequestsException("Order creation rate limit exceeded. Please retry shortly.");
        }

        OrderService.CreateOrderResult result = orderService.createOrder(idempotencyKey, request);
        return switch (result.outcome()) {
            case CREATED -> ResponseEntity
                .created(URI.create("/api/v1/orders/" + result.order().id()))
                .body(result.order());
            case REPLAY -> ResponseEntity.ok(result.order());
            case OUT_OF_STOCK -> {
                ProblemDetail pd = ProblemDetail.forStatusAndDetail(
                    HttpStatus.CONFLICT,
                    result.order().failureReason() != null
                        ? result.order().failureReason()
                        : "Insufficient stock"
                );
                pd.setTitle("Out of stock");
                pd.setType(URI.create("https://fulfillment.local/errors/out-of-stock"));
                pd.setProperty("orderId", result.order().id().toString());
                pd.setProperty("status", result.order().status().name());
                yield ResponseEntity.status(HttpStatus.CONFLICT).body(pd);
            }
        };
    }

    @GetMapping
    public List<OrderSummaryResponse> listOrders(
            @RequestParam(required = false) OrderStatus status,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        return orderService.listOrders(status, limit, offset).stream()
            .map(OrderSummaryResponse::from)
            .toList();
    }

    @GetMapping("/{id}")
    public OrderDetailResponse getOrder(@PathVariable UUID id) {
        return orderService.getOrderDetail(id);
    }

    @GetMapping("/{id}/events")
    public List<OrderEventLogEntry> getOrderEvents(@PathVariable UUID id) {
        if (orderRepository.findById(id).isEmpty()) {
            throw new ResourceNotFoundException("Order not found: " + id);
        }
        return eventLogRepository.findByOrderId(id);
    }

    private String resolveClientKey(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
