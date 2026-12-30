package com.fulfillment.payment;

import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Verifies HMAC-SHA256 webhook signatures over {@code timestamp.rawBody}
 * and rejects timestamps outside the allowed skew window.
 */
@Component
public class HmacWebhookVerifier {

    private static final String HMAC_ALG = "HmacSHA256";
    private final byte[] secretBytes;
    private final long maxSkewSeconds;

    public HmacWebhookVerifier(
            @Value("${app.webhook.secret}") String secret,
            @Value("${app.webhook.max-skew-seconds:300}") long maxSkewSeconds) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("app.webhook.secret (WEBHOOK_SECRET) must not be blank");
        }
        this.secretBytes = secret.getBytes(StandardCharsets.UTF_8);
        this.maxSkewSeconds = maxSkewSeconds;
    }

    public VerificationResult verify(String timestampHeader, String signatureHeader, byte[] rawBody) {
        if (timestampHeader == null || timestampHeader.isBlank()
                || signatureHeader == null || signatureHeader.isBlank()) {
            return VerificationResult.MISSING_HEADERS;
        }
        long timestampSeconds;
        try {
            timestampSeconds = Long.parseLong(timestampHeader.trim());
        } catch (NumberFormatException ex) {
            return VerificationResult.INVALID_TIMESTAMP;
        }

        long nowSeconds = Instant.now().getEpochSecond();
        if (Math.abs(nowSeconds - timestampSeconds) > maxSkewSeconds) {
            return VerificationResult.TIMESTAMP_OUT_OF_WINDOW;
        }

        String providedHex = signatureHeader.trim();
        if (providedHex.startsWith("sha256=")) {
            providedHex = providedHex.substring("sha256=".length());
        }
        String expectedHex = computeSignatureHex(timestampHeader.trim(), rawBody);
        boolean matches = MessageDigest.isEqual(
            expectedHex.getBytes(StandardCharsets.UTF_8),
            providedHex.toLowerCase().getBytes(StandardCharsets.UTF_8)
        );
        return matches ? VerificationResult.VALID : VerificationResult.INVALID_SIGNATURE;
    }

    public String computeSignatureHex(String timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secretBytes, HMAC_ALG));
            mac.update(timestamp.getBytes(StandardCharsets.UTF_8));
            mac.update((byte) '.');
            byte[] digest = mac.doFinal(rawBody);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", ex);
        }
    }

    public enum VerificationResult {
        VALID,
        MISSING_HEADERS,
        INVALID_TIMESTAMP,
        TIMESTAMP_OUT_OF_WINDOW,
        INVALID_SIGNATURE
    }
}
