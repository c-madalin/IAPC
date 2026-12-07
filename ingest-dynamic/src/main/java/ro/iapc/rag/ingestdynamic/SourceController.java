package ro.iapc.rag.ingestdynamic;

import java.net.URI;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/** Story 2 endpoints. docs/contracts.md describes them. */
@RestController
public class SourceController {

    private static final Logger log = LoggerFactory.getLogger(SourceController.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Body of {@code POST /sources}. */
    public record SourcesRequest(List<SourceSpec> sources) {}

    /** Body of {@code POST /webhooks/vendor}: an event id and one source. */
    public record VendorEvent(String id, String url, String repo, String ref, String path) {

        SourceSpec source() {
            return new SourceSpec(url, repo, ref, path);
        }
    }

    private final DynamicIngestionService ingestion;
    private final UrlGuard guard;
    private final WebhookVerifier webhooks;
    private final IngestionJobs jobs;

    public SourceController(
            DynamicIngestionService ingestion, UrlGuard guard, WebhookVerifier webhooks, IngestionJobs jobs) {
        this.ingestion = ingestion;
        this.guard = guard;
        this.webhooks = webhooks;
        this.jobs = jobs;
    }

    /** Ingests every source now and reports each one. One failed source doesn't stop the others. */
    @PostMapping("/sources")
    public List<DynamicIngestionService.Result> ingest(@RequestBody SourcesRequest request) {
        if (request == null || request.sources() == null || request.sources().isEmpty()) {
            throw new IllegalArgumentException("sources must list at least one {\"url\"} or {\"repo\"}");
        }
        return ingestion.ingestAll(request.sources());
    }

    /** Removes every version of a dynamic document. */
    @DeleteMapping("/sources")
    public DynamicIngestionService.Result delete(@RequestParam String docId) {
        DynamicIngestionService.Result result = ingestion.delete(docId);
        if (result.chunks() == 0) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no chunks for " + docId);
        }
        return result;
    }

    /**
     * Verifies the HMAC signature over the raw body, drops repeated event ids and queues the ingestion. 401 for a
     * missing or wrong signature, 400 for a payload or URL the controls refuse, 202 when queued, 200 for a repeat.
     */
    @PostMapping("/webhooks/vendor")
    public ResponseEntity<Map<String, Object>> vendorWebhook(
            @RequestBody(required = false) byte[] body,
            @RequestHeader(name = WebhookVerifier.SIGNATURE_HEADER, required = false) String signature,
            @RequestHeader(name = WebhookVerifier.EVENT_ID_HEADER, required = false) String eventIdHeader) {
        byte[] raw = body == null ? new byte[0] : body;
        if (!webhooks.verify(raw, signature)) {
            log.warn("Rejected vendor webhook: {} signature", signature == null ? "missing" : "invalid");
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "invalid webhook signature");
        }
        VendorEvent event;
        try {
            event = JSON.readValue(raw, VendorEvent.class);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("webhook body is not a valid event: " + e.getOriginalMessage());
        }
        String eventId = eventIdHeader != null && !eventIdHeader.isBlank() ? eventIdHeader : event.id();
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("webhook event needs an id (body \"id\" or the X-Event-Id header)");
        }
        SourceSpec source = event.source();
        source.validate();
        if (source.url() != null) {
            guard.checkUrl(URI.create(source.url().strip()));
        }
        if (!webhooks.firstDelivery(eventId)) {
            log.info("Ignored repeated vendor event {}", eventId);
            return ResponseEntity.ok(Map.of("eventId", eventId, "status", "duplicate"));
        }
        return jobs.submit(source.describe(), "webhook:" + eventId, () -> ingestion.ingestOrThrow(source))
                .<ResponseEntity<Map<String, Object>>>map(job -> ResponseEntity.status(HttpStatus.ACCEPTED)
                        .body(Map.of("eventId", eventId, "status", "queued", "jobId", job.id())))
                .orElseGet(() -> ResponseEntity.ok(Map.of("eventId", eventId, "status", "duplicate")));
    }

    @GetMapping("/jobs")
    public List<IngestionJobs.JobView> jobs() {
        return jobs.recent();
    }

    @GetMapping("/jobs/{id}")
    public IngestionJobs.JobView job(@PathVariable String id) {
        return jobs.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no job " + id));
    }
}
