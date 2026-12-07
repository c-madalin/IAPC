package ro.iapc.rag.retrieval.pre;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ResourceLoader;

@Configuration(proxyBeanMethods = false)
class RetrievalConfiguration {

    private static final Logger log = LoggerFactory.getLogger(RetrievalConfiguration.class);

    @Bean
    AcronymExpander acronymExpander(RetrievalProperties properties, ResourceLoader resources) {
        AcronymExpander expander = AcronymExpander.load(resources.getResource(properties.acronymsFile()));
        log.info("Loaded {} acronyms from {}", expander.size(), properties.acronymsFile());
        return expander;
    }
}
