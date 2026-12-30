package com.fulfillment.payment;

import java.net.URI;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping("/api/v1/webhooks")
public class WebhookController {

    private final HmacWebhookVerifier verifier;
    private final PaymentWebhookService webhookService;
    private final JsonMapper jsonMapper;

    public WebhookController(
            HmacWebhookVerifier verifier,
            PaymentWebhookService webhookService,
            JsonMapper jsonMapper) {
        this.verifier = verifier;
        this.webhookService = webhookService;
        this.jsonMapper = jsonMapper;
    }

    @PostMapping("/payments")
    public ResponseEntity<?> handlePaymentWebhook(
            @RequestHeader(value = "X-Webhook-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Webhook-Signature", required = false) String signature,
            @RequestBody byte[] rawBody) {
        HmacWebhookVerifier.VerificationResult verification = verifier.verify(timestamp, signature, rawBody);
        if (verification != HmacWebhookVerifier.VerificationResult.VALID) {
            ProblemDetail pd = ProblemDetail.forStatusAndDetail(
                HttpStatus.UNAUTHORIZED,
                "Webhook verification failed: " + verification
            );
            pd.setTitle("Invalid webhook signature");
            pd.setType(URI.create("https://fulfillment.local/errors/invalid-webhook-signature"));
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(pd);
        }

        PaymentWebhookPayload payload;
        try {
            payload = jsonMapper.readValue(rawBody, PaymentWebhookPayload.class);
        } catch (RuntimeException ex) {
            ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Malformed webhook JSON");
            pd.setTitle("Bad request");
            pd.setType(URI.create("https://fulfillment.local/errors/bad-request"));
            return ResponseEntity.badRequest().body(pd);
        }

        return ResponseEntity.ok(webhookService.processVerifiedWebhook(payload, rawBody));
    }
}
