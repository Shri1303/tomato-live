package com.tomato.live.payment;

import com.tomato.live.common.config.TomatoProperties;
import com.tomato.live.common.error.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

@Component
public class WebhookSignatureVerifier {

    private final byte[] secretBytes;
    private final long maxDriftSeconds;

    public WebhookSignatureVerifier(TomatoProperties properties) {
        this.secretBytes = properties.payment().webhookSecret().getBytes(StandardCharsets.UTF_8);
        this.maxDriftSeconds = properties.payment().maxTimestampDriftSeconds();
    }

    public void verify(String signatureHeader, byte[] rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw unauthorized("MISSING_WEBHOOK_SIGNATURE", "Missing X-Signature header");
        }
        if (rawBody == null || rawBody.length == 0) {
            throw unauthorized("EMPTY_WEBHOOK_BODY", "Webhook body cannot be empty");
        }

        String timestampRaw = null;
        List<String> signatures = new ArrayList<>();

        for (String part : signatureHeader.split(",")) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0 || eq == trimmed.length() - 1) {
                continue;
            }
            String key = trimmed.substring(0, eq).trim();
            String val = trimmed.substring(eq + 1).trim();
            if ("t".equals(key)) {
                timestampRaw = val;
            } else if ("v1".equals(key)) {
                signatures.add(val);
            }
        }

        if (timestampRaw == null || signatures.isEmpty()) {
            throw unauthorized("INVALID_WEBHOOK_SIGNATURE", "Malformed X-Signature header");
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(timestampRaw);
        } catch (NumberFormatException ex) {
            throw unauthorized("INVALID_WEBHOOK_SIGNATURE", "Invalid timestamp in X-Signature header");
        }

        long drift = Math.abs(Instant.now().getEpochSecond() - timestamp);
        if (drift > maxDriftSeconds) {
            throw unauthorized("WEBHOOK_TIMESTAMP_EXPIRED", "Webhook timestamp outside allowed replay window");
        }

        byte[] expectedMac = computeHmacSha256(timestampRaw, rawBody);

        boolean matched = false;
        for (String sigHex : signatures) {
            byte[] providedMac = parseHexSafely(sigHex);
            if (providedMac != null && MessageDigest.isEqual(expectedMac, providedMac)) {
                matched = true;
                break;
            }
        }

        if (!matched) {
            throw unauthorized("INVALID_WEBHOOK_SIGNATURE", "Webhook signature verification failed");
        }
    }

    public byte[] computeHmacSha256(String timestamp, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secretBytes, "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(rawBody);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256", ex);
        }
    }

    private static byte[] parseHexSafely(String hex) {
        if (hex == null || hex.length() != 64) {
            return null;
        }
        try {
            return HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static ApiException unauthorized(String code, String message) {
        return new ApiException(HttpStatus.UNAUTHORIZED, code, message);
    }
}
