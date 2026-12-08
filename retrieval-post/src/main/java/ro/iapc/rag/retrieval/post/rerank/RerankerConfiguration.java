package ro.iapc.rag.retrieval.post.rerank;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

@Configuration(proxyBeanMethods = false)
class RerankerConfiguration {

    /**
     * Lazy, so it's only created when something injects it. Tests declare a {@code @Primary} fake, and then this bean
     * is never created and the model is never downloaded or loaded.
     */
    @Bean(destroyMethod = "close")
    @Lazy
    CrossEncoderReranker crossEncoderReranker(RerankProperties properties) {
        return CrossEncoderReranker.loadInBackground(properties);
    }
}
