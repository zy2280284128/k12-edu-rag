package com.example.airag.chatService.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 问答服务配置：只含编排需要的参数，数据与检索由 knowledge-service 提供。 */
@ConfigurationProperties(prefix = "app")
public record AppProperties(Rag rag) {

    public record Rag(
            String dataDir,
            String promptDir,
            int topK,
            int candidateK,
            int maxQuestionLength,
            boolean hybridEnabled,
            boolean rerankEnabled,
            int rerankTopN
    ) {
    }
}
