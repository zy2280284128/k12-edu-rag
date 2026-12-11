package com.example.airag.chatService.client;

import com.example.airag.common.dto.HitDto;
import com.example.airag.common.dto.RetrieveRequest;
import com.example.airag.common.dto.RetrieveResponse;
import com.example.airag.common.dto.ScopeRequest;
import com.example.airag.common.dto.ScopeResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * chat-service 访问 knowledge-service 的唯一通道。
 * <p>
 * 所有取数（检索、关键词、范围解析、片段正文、统计）都走这里，
 * chat-service 自身不碰数据库与向量索引——这是服务边界的物理保证。
 * <p>
 * 错误语义：上游不可用/报错时统一转成带人话的 IllegalStateException，
 * 由 controller 的 error 事件或 GlobalExceptionHandler 兜住。
 * 4xx 会保留 knowledge 给的业务文案（例如"分类下还没有已入库文档"），
 * 因为那类错误对用户有指导意义，不该被压成"服务内部错误"。
 */
@Component
public class KnowledgeClient {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeClient.class);

    /** 取数统一超时：检索很快，30s 还没回来基本是对方挂了 */
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private final WebClient web;
    private final ObjectMapper om;

    public KnowledgeClient(WebClient.Builder builder, ObjectMapper om,
                           @Value("${app.knowledge.base-url:http://localhost:8081}") String baseUrl) {
        this.om = om;
        this.web = builder.baseUrl(baseUrl)
                .defaultHeader("Accept", "application/json")
                .codecs(c -> c.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
                .build();
    }

    public RetrieveResponse retrieve(String query, int topK, Set<String> sources,
                                     boolean hybrid, boolean rerank) {
        RetrieveRequest req = new RetrieveRequest(query, topK, hybrid, rerank, sources, false);
        return call("检索", () -> web.post().uri("/internal/retrieve").bodyValue(req).retrieve()
                .bodyToMono(RetrieveResponse.class).block(TIMEOUT));
    }

    public List<HitDto> retrieveHits(String query, int topK, Set<String> sources,
                                     boolean hybrid, boolean rerank) {
        RetrieveResponse r = retrieve(query, topK, sources, hybrid, rerank);
        return r == null || r.hits() == null ? List.of() : r.hits();
    }

    public List<HitDto> keyword(String query, int topK, Set<String> sources) {
        RetrieveRequest req = new RetrieveRequest(query, topK, false, false, sources, false);
        List<HitDto> hits = call("关键词检索", () -> web.post().uri("/internal/keyword").bodyValue(req)
                .retrieve()
                .bodyToMono(new ParameterizedTypeReference<List<HitDto>>() {
                })
                .block(TIMEOUT));
        return hits == null ? List.of() : hits;
    }

    public ScopeResponse resolveScope(List<String> sources, String categoryId) {
        return resolveScope(sources, categoryId, null);
    }

    /**
     * 带权限范围的范围解析：allowedCategories 来自网关注入的 X-User-Scopes，
     * 由 knowledge-service 与用户自选范围取交集。null / 含 ALL 表示不限。
     */
    public ScopeResponse resolveScope(List<String> sources, String categoryId, List<String> allowedCategories) {
        return call("范围解析", () -> web.post().uri("/internal/scope/resolve")
                .bodyValue(new ScopeRequest(sources, categoryId, allowedCategories)).retrieve()
                .bodyToMono(ScopeResponse.class).block(TIMEOUT));
    }

    public Map<String, Object> chunk(String id) {
        Map<String, Object> m = call("取片段", () -> web.get().uri("/internal/chunks/{id}", id).retrieve()
                .bodyToMono(new ParameterizedTypeReference<Map<String, Object>>() {
                })
                .block(TIMEOUT));
        return m == null ? Map.of() : m;
    }

    public Map<String, Integer> documents() {
        Map<String, Integer> m = call("文档清单", () -> web.get().uri("/internal/documents").retrieve()
                .bodyToMono(new ParameterizedTypeReference<Map<String, Integer>>() {
                })
                .block(TIMEOUT));
        return m == null ? Map.of() : m;
    }

    public Map<String, Object> stats() {
        Map<String, Object> m = call("入库统计", () -> web.get().uri("/internal/stats").retrieve()
                .bodyToMono(new ParameterizedTypeReference<Map<String, Object>>() {
                })
                .block(TIMEOUT));
        return m == null ? Map.of() : m;
    }

    /**
     * 索引版本号（源文件 hash 的摘要）。答案缓存用它判断"文档有没有变过"。
     * 取不到时返回 "unknown"：宁可让缓存永远不命中，也不能拿旧答案糊用户。
     */
    public String version() {
        try {
            Map<String, String> m = web.get().uri("/internal/version").retrieve()
                    .bodyToMono(new ParameterizedTypeReference<Map<String, String>>() {
                    })
                    .block(TIMEOUT);
            return m == null ? "unknown" : m.getOrDefault("version", "unknown");
        } catch (Exception e) {
            log.warn("knowledge version unavailable: {}", e.getMessage());
            return "unknown";
        }
    }

    /** 探测 knowledge-service 是否就绪（启动脚本与健康检查用） */
    public boolean ping() {
        try {
            stats();
            return true;
        } catch (Exception e) {
            log.debug("knowledge ping failed: {}", e.getMessage());
            return false;
        }
    }

    /** 统一的上游调用包装：把人话错误和原始堆栈分开，日志留细节、用户看结论 */
    private <T> T call(String what, Supplier<T> body) {
        try {
            return body.get();
        } catch (WebClientResponseException e) {
            int status = e.getStatusCode().value();
            String detail = extractMessage(e);
            log.warn("knowledge-service {} failed: {} {}", what, status, detail);
            if (status >= 400 && status < 500) {
                throw new IllegalArgumentException(detail);
            }
            throw new IllegalStateException("知识服务" + what + "失败（" + status + "）：" + detail);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.warn("knowledge-service {} unavailable: {}", what, e.toString());
            throw new IllegalStateException(
                    "知识服务不可用（" + what + "），请确认 knowledge-service(8081) 已启动", e);
        }
    }

    /** 从 knowledge 的 ApiError 体里取 message；取不到就退回原始 body */
    private String extractMessage(WebClientResponseException e) {
        String raw = e.getResponseBodyAsString();
        try {
            JsonNode n = om.readTree(raw);
            String msg = n.path("message").asText("");
            if (!msg.isBlank()) return msg;
        } catch (Exception ignore) {
            // 非 JSON 响应，按原文返回
        }
        return raw == null || raw.isBlank() ? e.getStatusText() : raw;
    }
}