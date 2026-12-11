package com.example.airag.knowledgeService.store;

import java.util.List;
import java.util.Map;

/**
 * 切片仓库接口（事实来源：knowledgeService_chunks / knowledgeService_sources 表）。
 * <p>
 * PgVectorStore 无法枚举全部片，而 BM25、删除、统计都需要全量正文，
 * 所以关系库里的切片表是事实来源，向量表只是索引。
 */
public interface IndexStore {

    record SourceMeta(String source, String hash, int chunks, List<String> ids, String updatedAt) {
    }

    /** 替换某文档的切片，返回需要先从向量库删掉的旧 chunk id */
    List<String> replaceSource(String source, String hash, List<Chunk> newChunks);

    /** 删除某文档，返回被删的 chunk id */
    List<String> removeSource(String source);

    SourceMeta metaOf(String source);

    List<Chunk> all();

    int totalChunks();

    Map<String, Integer> documents();

    /** 只清业务表，向量由调用方按返回的 id 删除 */
    List<String> clearAll();

    Chunk chunkById(String id);
}
