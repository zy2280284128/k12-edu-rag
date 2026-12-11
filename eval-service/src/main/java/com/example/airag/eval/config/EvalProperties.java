package com.example.airag.eval.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** 评测服务配置：数据集/报告目录 + 判卷参数。 */
@ConfigurationProperties(prefix = "app")
public record EvalProperties(
        String evalDir,
        String chatBaseUrl,
        int chunkSize,
        int chunkOverlap,
        int topK,
        int candidateK,
        String rerankModel
) {
}
