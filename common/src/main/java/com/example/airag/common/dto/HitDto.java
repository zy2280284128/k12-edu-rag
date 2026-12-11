package com.example.airag.common.dto;

/** 检索命中。跨服务传输用，字段与知识服务的 Hit 一一对应。 */
public record HitDto(
        String chunkId,
        String source,
        int seq,
        String text,
        double similarity,
        double score
) {
    /** 重排后用 relevance 分覆盖 score，其余字段不变 */
    public HitDto withScore(double newScore) {
        return new HitDto(chunkId, source, seq, text, similarity, newScore);
    }
}
