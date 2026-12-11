package com.example.airag.common.dto;

import java.util.List;

/** 问答 RPC 响应：一次性返回完整答案（非流式），供评测判卷。 */
public record AskResponse(
        String answer,
        List<CitationDto> citations
) {
}
