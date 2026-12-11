package com.example.airag.knowledgeService.retrieval;

import java.util.List;

/** 重排服务接口：把召回的候选片精排到 topN */
public interface RerankService {

    record Result(int index, double score) {
    }

    List<Result> rerank(String query, List<String> docs, int topN);
}
