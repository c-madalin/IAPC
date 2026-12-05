package ro.iapc.rag.ingestdynamic;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Story 2 Task 3: HMAC verification and event de-duplication. */
class WebhookVerifierTest {

    private static final byte[] BODY =
            "{\"id\":\"evt-1\",\"url\":\"https://docs.example.org/\"}".getBytes(StandardCharsets.UTF_8);

    private final WebhookVerifier verifier =
            new WebhookVerifier(TestProperties.defaults().secret("s3cret").build());

    @Test
    void acceptsTheSignatureOfTheExactBody() {
        assertThat(verifier.verify(BODY, WebhookVerifier.signatureHeader("s3cret", BODY)))
                .isTrue();
    }

    @Test
    void rejectsAWrongMissingOrMalformedSignature() {
        assertThat(verifier.verify(BODY, WebhookVerifier.signatureHeader("other", BODY)))
                .isFalse();
        assertThat(verifier.verify(BODY, null)).isFalse();
        assertThat(verifier.verify(BODY, "sha256=not-hex")).isFalse();
        assertThat(verifier.verify(BODY, "sha1=abcd")).isFalse();
        byte[] tampered = "{\"id\":\"evt-1\",\"url\":\"https://evil.example/\"}".getBytes(StandardCharsets.UTF_8);
        assertThat(verifier.verify(tampered, WebhookVerifier.signatureHeader("s3cret", BODY)))
                .isFalse();
    }

    @Test
    void rejectsEverythingWithoutASecret() {
        WebhookVerifier unconfigured =
                new WebhookVerifier(TestProperties.defaults().secret("").build());
        assertThat(unconfigured.configured()).isFalse();
        assertThat(unconfigured.verify(BODY, WebhookVerifier.signatureHeader("s3cret", BODY)))
                .isFalse();
    }

    @Test
    void reportsARepeatedEventIdInsideTheWindowOnly() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-05T10:00:00Z"));
        Clock clock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(java.time.ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        WebhookVerifier windowed = new WebhookVerifier(
                TestProperties.defaults().dedupeWindow(Duration.ofMinutes(10)).build(), clock);

        assertThat(windowed.firstDelivery("evt-1")).isTrue();
        assertThat(windowed.firstDelivery("evt-1")).isFalse();
        assertThat(windowed.firstDelivery("evt-2")).isTrue();

        now.set(now.get().plus(Duration.ofMinutes(11)));
        assertThat(windowed.firstDelivery("evt-1")).isTrue();
    }
}
