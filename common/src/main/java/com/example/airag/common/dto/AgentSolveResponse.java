package com.example.airag.common.dto;

import java.util.List;

/** Agent 求解结果：answer + 引用 + 步数/工具调用次数（评测对照用）。 */
public record AgentSolveResponse(
        String answer,
        List<CitationDto> citations,
        int steps,
        long ms
) {
}
