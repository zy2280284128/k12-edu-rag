package com.example.airag.knowledgeService.retrieval;

import com.example.airag.knowledgeService.config.AppProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 重排实现：交叉编码器两阶段检索，任何异常降级为原顺序。
 */
@Service
public class RerankServiceImpl implements RerankService {

    private static final Logger log = LoggerFactory.getLogger(RerankServiceImpl.class);

    record Resp(List<Item> results) {
    }

    record Item(int index, @JsonProperty("relevance_score") double relevanceScore) {
    }

    private final RestClient http;
    private final AppProperties props;

    public RerankServiceImpl(AppProperties props) {
        this.props = props;
        this.http = RestClient.builder()
                .baseUrl(props.embedding().baseUrl())
                .defaultHeader("Authorization", "Bearer " + props.embedding().apiKey())
                .build();
    }

    @Override
    public List<Result> rerank(String query, List<String> docs, int topN) {
        if (docs.isEmpty()) return List.of();
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("model", props.rag().rerankModel());
            body.put("query", query);
            body.put("documents", docs);
            body.put("top_n", Math.min(topN, docs.size()));
            body.put("return_documents", false);

            Resp resp = http.post()
                    .uri("/v1/rerank")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(Resp.class);

            if (resp == null || resp.results() == null || resp.results().isEmpty()) {
                return fallback(docs.size());
            }
            return resp.results().stream()
                    .map(r -> new Result(r.index(), r.relevanceScore()))
                    .toList();
        } catch (Exception e) {
            log.warn("rerank failed, fallback to original order: {}", e.getMessage());
            return fallback(docs.size());
        }
    }

    private static List<Result> fallback(int n) {
        List<Result> r = new ArrayList<>(n);
        for (int i = 0; i < n; i++) r.add(new Result(i, 1.0 - i * 0.01));
        return r;
    }
}
