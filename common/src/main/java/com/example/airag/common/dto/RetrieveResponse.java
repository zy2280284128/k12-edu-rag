package com.example.airag.common.dto;

import java.util.List;

/** 检索 RPC 响应。debug 三段结果仅在 debug=true 时填充。 */
public record RetrieveResponse(
        List<HitDto> hits,
        List<HitDto> vector,
        List<HitDto> bm25,
        List<HitDto> fused,
        int totalChunks
) {
    public static RetrieveResponse of(List<HitDto> hits, int totalChunks) {
        return new RetrieveResponse(hits, List.of(), List.of(), List.of(), totalChunks);
    }
}
