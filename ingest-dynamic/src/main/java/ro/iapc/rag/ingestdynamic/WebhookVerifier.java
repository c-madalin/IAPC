package ro.iapc.rag.ingestdynamic;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Checks vendor webhook signatures and remembers event ids (Story 2 Task 3).
 *
 * <p>The vendor sends {@code X-Signature: sha256=<hex>}, the HMAC-SHA256 of the raw request body under the shared
 * secret. The comparison runs in constant time. With no secret configured, no signature is valid.
 */
public class WebhookVerifier {

    public static final String SIGNATURE_HEADER = "X-Signature";
    public static final String EVENT_ID_HEADER = "X-Event-Id";
    private static final String PREFIX = "sha256=";
    private static final String ALGORITHM = "HmacSHA256";

    private final byte[] secret;
    private final Duration dedupeWindow;
    private final Clock clock;
    private final Map<String, Instant> seen = new LinkedHashMap<>();

    public WebhookVerifier(DynamicIngestProperties properties) {
        this(properties, Clock.systemUTC());
    }

    WebhookVerifier(DynamicIngestProperties properties, Clock clock) {
        this.secret = properties.webhookSecret().getBytes(StandardCharsets.UTF_8);
        this.dedupeWindow = properties.dedupeWindow();
        this.clock = clock;
    }

    public boolean configured() {
        return secret.length > 0;
    }

    /** True when {@code header} carries the HMAC of {@code body}. False for a missing, malformed or wrong header. */
    public boolean verify(byte[] body, String header) {
        if (!configured() || header == null || !header.startsWith(PREFIX)) {
            return false;
        }
        byte[] given;
        try {
            given = HexFormat.of().parseHex(header.substring(PREFIX.length()).strip());
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(sign(secret, body), given);
    }

    /** {@code sha256=<hex>} for {@code body}. The vendor side of the contract, used by tests and docs examples. */
    public static String signatureHeader(String secret, byte[] body) {
        return PREFIX + HexFormat.of().formatHex(sign(secret.getBytes(StandardCharsets.UTF_8), body));
    }

    /**
     * Records {@code eventId} and returns true the first time it is seen within the dedupe window, false for a
     * repeat.
     */
    public boolean firstDelivery(String eventId) {
        Instant now = clock.instant();
        synchronized (seen) {
            Iterator<Map.Entry<String, Instant>> it = seen.entrySet().iterator();
            while (it.hasNext()) {
                if (it.next().getValue().plus(dedupeWindow).isBefore(now)) {
                    it.remove();
                } else {
                    break;
                }
            }
            return seen.putIfAbsent(eventId, now) == null;
        }
    }

    private static byte[] sign(byte[] key, byte[] body) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(key, ALGORITHM));
            return mac.doFinal(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }
}
