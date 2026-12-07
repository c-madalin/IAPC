package ro.iapc.rag.ingestdynamic;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class DynamicIngestConfiguration {

    private static final Logger log = LoggerFactory.getLogger(DynamicIngestConfiguration.class);

    @Bean
    UrlGuard urlGuard(DynamicIngestProperties properties) {
        if (!properties.blockPrivateNetworks()) {
            log.warn("rag.dynamic.block-private-networks is off: fetches may reach private and metadata addresses");
        }
        if (!properties.httpsOnly()) {
            log.warn("rag.dynamic.https-only is off: plain http URLs are allowed");
        }
        log.info("Allowed domains for URL ingestion: {}", properties.allowedDomains());
        return new UrlGuard(properties);
    }

    @Bean
    SafeFetcher safeFetcher(DynamicIngestProperties properties, UrlGuard guard) {
        return new SafeFetcher(properties, guard);
    }

    @Bean
    IngestionJobs ingestionJobs(DynamicIngestProperties properties, MeterRegistry meters) {
        return new IngestionJobs(properties, meters);
    }

    @Bean
    WebhookVerifier webhookVerifier(DynamicIngestProperties properties) {
        WebhookVerifier verifier = new WebhookVerifier(properties);
        if (!verifier.configured()) {
            log.warn("VENDOR_WEBHOOK_SECRET is empty: every webhook call will get 401");
        }
        return verifier;
    }

    @Bean
    DropFolderWatcher dropFolderWatcher(
            DynamicIngestProperties properties, DynamicIngestionService ingestion, IngestionJobs jobs) {
        return new DropFolderWatcher(properties, ingestion, jobs);
    }
}
