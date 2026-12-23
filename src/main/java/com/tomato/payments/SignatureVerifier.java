package com.tomato.payments;

import com.tomato.common.Clock;
import com.tomato.common.ErrorCode;
import com.tomato.common.TomatoException;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * Verifies X-Signature: t=<unix>,v1=<hex>[,v1=<hex>...] over raw request bytes.
 * Enforces a ±300 s replay window and constant-time equality. Never logs secrets or signatures.
 */
@Component
public class SignatureVerifier {

    private static final long MAX_SKEW_SECONDS = 300L;
    private static final int MAX_V1_SIGNATURES = 4;
    private static final String HMAC_ALG = "HmacSHA256";

    private final WebhookProperties properties;
    private final Clock clock;

    public SignatureVerifier(WebhookProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    public void verify(String signatureHeader, byte[] rawBody) {
        List<String> secrets = properties.secrets();
        if (secrets.isEmpty()) {
            throw new TomatoException(ErrorCode.BAD_SIGNATURE, "Webhook secret is not configured");
        }
        ParsedSignature parsed = parseHeader(signatureHeader);

        long nowEpochSec = clock.now().getEpochSecond();
        if (parsed.timestamp() < nowEpochSec - MAX_SKEW_SECONDS
                || parsed.timestamp() > nowEpochSec + MAX_SKEW_SECONDS) {
            throw new TomatoException(ErrorCode.STALE_WEBHOOK, "Webhook timestamp is outside the 5-minute window");
        }

        byte[] signedPayload = buildSignedPayload(parsed.timestamp(), rawBody);
        for (String secret : secrets) {
            byte[] expected = computeHmac(secret, signedPayload);
            for (String candidateHex : parsed.v1HexValues()) {
                byte[] candidate = tryDecodeHex(candidateHex);
                if (candidate != null && MessageDigest.isEqual(expected, candidate)) {
                    return;
                }
            }
        }
        throw new TomatoException(ErrorCode.BAD_SIGNATURE, "Invalid webhook signature");
    }

    private ParsedSignature parseHeader(String header) {
        if (header == null || header.isBlank()) {
            throw new TomatoException(ErrorCode.BAD_SIGNATURE, "Missing X-Signature header");
        }
        Long timestamp = null;
        List<String> v1Values = new ArrayList<>();
        for (String part : header.split(",")) {
            String trimmed = part.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0 || eq == trimmed.length() - 1) {
                continue;
            }
            String key = trimmed.substring(0, eq).trim();
            String value = trimmed.substring(eq + 1).trim();
            if ("t".equals(key)) {
                try {
                    timestamp = Long.parseLong(value);
                } catch (NumberFormatException ex) {
                    throw new TomatoException(ErrorCode.BAD_SIGNATURE, "Malformed webhook timestamp");
                }
            } else if ("v1".equals(key) && !value.isEmpty()) {
                if (v1Values.size() >= MAX_V1_SIGNATURES) {
                    throw new TomatoException(ErrorCode.BAD_SIGNATURE, "Too many webhook signature entries");
                }
                v1Values.add(value);
            }
        }
        if (timestamp == null || v1Values.isEmpty()) {
            throw new TomatoException(ErrorCode.BAD_SIGNATURE, "Malformed X-Signature header");
        }
        return new ParsedSignature(timestamp, v1Values);
    }

    private byte[] buildSignedPayload(long timestamp, byte[] rawBody) {
        byte[] prefix = (timestamp + ".").getBytes(StandardCharsets.UTF_8);
        byte[] body = rawBody != null ? rawBody : new byte[0];
        byte[] combined = new byte[prefix.length + body.length];
        System.arraycopy(prefix, 0, combined, 0, prefix.length);
        System.arraycopy(body, 0, combined, prefix.length, body.length);
        return combined;
    }

    static byte[] computeHmac(String secret, byte[] payload) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_ALG));
            return mac.doFinal(payload);
        } catch (Exception ex) {
            throw new IllegalStateException("HMAC-SHA256 computation failed", ex);
        }
    }

    private byte[] tryDecodeHex(String hex) {
        try {
            return HexFormat.of().parseHex(hex);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private record ParsedSignature(long timestamp, List<String> v1HexValues) {}
}
