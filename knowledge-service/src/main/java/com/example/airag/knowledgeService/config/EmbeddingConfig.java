package com.example.airag.knowledgeService.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.retry.support.RetryTemplate;

/** 向量化走硅基流动（bge-m3），与对话模型（DeepSeek）分开装配。 */
@Configuration
public class EmbeddingConfig {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingConfig.class);

    @Bean
    public EmbeddingModel embeddingModel(AppProperties props) {
        AppProperties.Embedding cfg = props.embedding();
        log.info("embedding provider baseUrl={}, model={}", cfg.baseUrl(), cfg.model());

        OpenAiApi api = OpenAiApi.builder()
                .baseUrl(cfg.baseUrl())
                .apiKey(cfg.apiKey())
                .build();
        OpenAiEmbeddingOptions options = OpenAiEmbeddingOptions.builder()
                .model(cfg.model())
                .build();
        RetryTemplate retry = RetryTemplate.builder()
                .maxAttempts(3)
                .fixedBackoff(2000)
                .build();
        return new OpenAiEmbeddingModel(api, MetadataMode.EMBED, options, retry);
    }
}
