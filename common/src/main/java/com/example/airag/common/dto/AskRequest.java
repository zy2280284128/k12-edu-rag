package com.example.airag.common.dto;

import java.util.List;

/** 问答 RPC 请求：eval 服务批量判卷时调用 chat-service 拿完整答案。 */
public record AskRequest(
        String question,
        List<String> sources,
        String categoryId,
        String conversationId,
        Boolean hybrid,
        Boolean rerank
) {
    public AskRequest(String question, List<String> sources, String categoryId, String conversationId) {
        this(question, sources, categoryId, conversationId, null, null);
    }

    public AskRequest(String question) {
        this(question, null, null, null, null, null);
    }
}
