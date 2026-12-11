package com.example.airag.common.dto;

import java.util.List;
import java.util.Set;

/**
 * 检索 RPC 请求。chat / eval 服务通过它调用 knowledge-service。
 * <p>
 * 为什么单独定义而不是复用前端的 AskRequest：内部 RPC 不需要会话 id、
 * 也不该让调用方决定 prompt，字段越少越容易保持兼容。
 */
public record RetrieveRequest(
        String query,
        int topK,
        boolean hybrid,
        boolean rerank,
        Set<String> sources,
        boolean debug
) {
    public RetrieveRequest {
        if (topK <= 0) topK = 5;
    }

    public static RetrieveRequest simple(String query) {
        return new RetrieveRequest(query, 5, false, false, null, false);
    }
}
