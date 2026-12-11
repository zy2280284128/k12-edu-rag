package com.example.airag.knowledgeService.store;

/**
 * 一片的最小事实单元。
 * id 必须和向量库里的 Document id 一致：向量库只按 id 存向量，正文和来源存在这里。
 */
public record Chunk(String id, String source, int seq, String text) {
}
