package com.example.airag.common.dto;

/** 引用片段，供前端展示与忠实度校验。 */
public record CitationDto(
        String source,
        String chunkId,
        String text,
        double similarity
) {
}
