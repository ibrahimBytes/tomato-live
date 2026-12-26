package dev.tomato.orders;

import dev.tomato.common.ApiException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

final class WebhookSignature {
    static void verify(String header, byte[] payload, String secret, Instant now) {
        if (header == null || header.isBlank()) throw ApiException.unauthorized("Missing X-Signature");
        String ts = null, hex = null;
        for (String entry: header.split(",")) {
            String[] parts = entry.trim().split("=", 2);
            if (parts.length != 2) continue;
            if (parts[0].equals("t")) {
                if (ts != null) throw ApiException.unauthorized("Invalid X-Signature");
                ts = parts[1];
            } else if (parts[0].equals("v1")) {
                if (hex != null) throw ApiException.unauthorized("Invalid X-Signature");
                hex = parts[1];
            }
        }
        if (ts == null || hex == null || !ts.matches("[0-9]{1,19}") || !hex.matches("[a-fA-F0-9]{64}"))
            throw ApiException.unauthorized("Invalid X-Signature");
        long timestamp;
        try { timestamp = Long.parseLong(ts); }
        catch (NumberFormatException e) { throw ApiException.unauthorized("Invalid X-Signature timestamp"); }
        long current = now.getEpochSecond();
        if (timestamp < current - 300 || timestamp > current + 300)
            throw ApiException.unauthorized("Webhook signature timestamp is outside 300-second window");
        byte[] expected = sign(ts, payload, secret);
        byte[] received = HexFormat.of().parseHex(hex);
        if (!MessageDigest.isEqual(expected, received))
            throw ApiException.unauthorized("Invalid webhook signature");
    }

    static byte[] sign(String timestamp, byte[] payload, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            mac.update((timestamp + ".").getBytes(StandardCharsets.UTF_8));
            return mac.doFinal(payload);
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("Unable to verify webhook", e);
        }
    }
}
