package com.example.airag.customerService.client;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;

/**
 * 客服服务访问 knowledge-service 的唯一通道。
 * <p>
 * 只做一件事：按分类名解析分类 id。客服端需要它来限定"只在客服语料里回答"，
 * 但分类 id 是知识库生成的（重建库就变），所以不能写进配置。
 * <p>
 * 注意这里没有"检索"方法：检索由 chat-service 负责，客服服务不碰向量索引，
 * 否则索引口径会有两个入口，出问题无从对照。
 */
@Component
public class KnowledgeClient {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeClient.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final WebClient web;

    public KnowledgeClient(WebClient.Builder builder,
                           @Value("${app.knowledge.base-url:http://localhost:8081}") String baseUrl) {
        this.web = builder.baseUrl(baseUrl)
                .defaultHeader("Accept", "application/json")
                .build();
    }

    /**
     * 按分类名取 id；找不到返回 null（前端据此降级为"全库检索"并提示配置问题）。
     * 这里吞掉异常而不是抛出：bootstrap 是页面首屏接口，知识库抖动不应该让整个客服页打不开。
     */
    public String categoryIdByName(String name) {
        try {
            JsonNode root = web.get().uri("/api/kb/categories")
                    .retrieve()
                    .bodyToMono(JsonNode.class)
                    .block(TIMEOUT);
            if (root == null) return null;
            for (JsonNode c : root.path("categories")) {
                if (name.equals(c.path("name").asText())) {
                    return c.path("id").asText(null);
                }
            }
            log.warn("知识库中找不到分类「{}」：客服将退化为全库范围", name);
            return null;
        } catch (Exception e) {
            log.warn("解析客服分类失败：{}", e.toString());
            return null;
        }
    }

    /** 健康检查用：知识库是否可达 */
    public boolean ping() {
        try {
            web.get().uri("/api/kb/stats").retrieve().toBodilessEntity().block(TIMEOUT);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 知识库规模：片数 + 文档数。客服页顶部那句"已接入 N 条知识"就用它，
     * 取不到返回 -1（前端显示"知识库未就绪"，不要把 0 当成真实值）。
     */
    public java.util.Map<String, Object> size() {
        java.util.Map<String, Object> body = new java.util.LinkedHashMap<>();
        try {
            JsonNode root = web.get().uri("/api/kb/stats")
                    .retrieve().bodyToMono(JsonNode.class).block(TIMEOUT);
            if (root == null) {
                body.put("chunks", -1);
                body.put("docs", -1);
                return body;
            }
            body.put("chunks", root.path("totalChunks").asInt(-1));
            body.put("docs", root.path("documents").size());
            return body;
        } catch (Exception e) {
            body.put("chunks", -1);
            body.put("docs", -1);
            return body;
        }
    }
}