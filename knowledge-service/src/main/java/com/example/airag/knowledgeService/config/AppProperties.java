package com.example.airag.knowledgeService.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 知识服务的配置。只保留本服务需要的字段，避免把问答/评测参数带进来。 */
@ConfigurationProperties(prefix = "app")
public record AppProperties(Rag rag, Embedding embedding) {

    public record Rag(
            String docsDir,
            String dataDir,
            int chunkSize,
            int chunkOverlap,
            String splitter,
            int topK,
            int candidateK,
            double similarityThreshold,
            boolean autoIngestOnStartup,
            boolean hybridEnabled,
            boolean rerankEnabled,
            int rerankTopN,
            String rerankModel
    ) {
    }

    public record Embedding(
            String baseUrl,
            String apiKey,
            String model,
            int dimensions
    ) {
    }
}
