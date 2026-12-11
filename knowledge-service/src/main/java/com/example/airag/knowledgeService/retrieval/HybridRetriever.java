package com.example.airag.knowledgeService.retrieval;

import com.example.airag.knowledgeService.config.AppProperties;
import com.example.airag.knowledgeService.store.Chunk;
import com.example.airag.knowledgeService.store.IndexStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 两路召回 + RRF 融合。与原项目逻辑一致，只把存储从文件换成 PostgreSQL。
 */
@Component
public class HybridRetriever {

    private static final Logger log = LoggerFactory.getLogger(HybridRetriever.class);
    private static final int RRF_K = 60;

    public record Hit(String chunkId, String source, int seq, String text, double similarity, double score) {
        public Hit withScore(double s) {
            return new Hit(chunkId, source, seq, text, similarity, s);
        }
    }

    public record DebugResult(List<Hit> vector, List<Hit> bm25, List<Hit> fused) {
    }

    private final VectorStore vectorStore;
    private final IndexStore indexStore;
    private final AppProperties props;

    private volatile Bm25Index bm25 = Bm25Index.of(List.of());
    private volatile double bm25Weight = 0.05;

    public HybridRetriever(VectorStore vectorStore, IndexStore indexStore, AppProperties props) {
        this.vectorStore = vectorStore;
        this.indexStore = indexStore;
        this.props = props;
    }

    public double bm25Weight() {
        return bm25Weight;
    }

    public void setBm25Weight(double w) {
        this.bm25Weight = Math.max(0.0, Math.min(1.0, w));
    }

    /** ingest / delete / clear / 启动加载之后都必须调一次 */
    public void refreshBm25() {
        long t0 = System.currentTimeMillis();
        this.bm25 = Bm25Index.of(indexStore.all());
        log.info("bm25 rebuilt: {} docs in {} ms", bm25.size(), System.currentTimeMillis() - t0);
    }

    public List<Hit> retrieve(String query, int topK, Set<String> sourceFilter, boolean hybrid) {
        if (!hybrid) return vectorHits(query, topK, sourceFilter);
        return fuse(query, topK, sourceFilter).fused();
    }

    public DebugResult debug(String query, int topK, Set<String> sourceFilter) {
        return fuse(query, topK, sourceFilter);
    }

    public List<Hit> keywordHits(String query, int topK, Set<String> sourceFilter) {
        return bm25Hits(query, topK, sourceFilter);
    }

    /**
     * BM25 单路召回。索引自带正文，不再回查数据库——
     * 序号多取一些再按来源过滤，避免"过滤掉一半后不足 topK"。
     */
    private List<Hit> bm25Hits(String query, int topK, Set<String> sourceFilter) {
        List<Hit> out = new ArrayList<>(topK);
        for (Map.Entry<String, Double> e : bm25.search(query, Math.max(topK * 4, topK))) {
            Chunk c = bm25.chunk(e.getKey());
            if (c == null || !match(c.source(), sourceFilter)) continue;
            out.add(new Hit(c.id(), c.source(), c.seq(), c.text(), 0.0, e.getValue()));
            if (out.size() >= topK) break;
        }
        return out;
    }

    private DebugResult fuse(String query, int topK, Set<String> sourceFilter) {
        List<Hit> vec = vectorHits(query, topK, sourceFilter);
        Map<String, Double> rrf = new HashMap<>();

        List<Hit> kw = bm25Hits(query, topK, sourceFilter);

        double vectorWeight = 1.0;
        double bm25Weight = this.bm25Weight;
        for (int i = 0; i < vec.size(); i++) {
            rrf.merge(vec.get(i).chunkId(), vectorWeight / (RRF_K + i + 1), Double::sum);
        }
        for (int i = 0; i < kw.size(); i++) {
            rrf.merge(kw.get(i).chunkId(), bm25Weight / (RRF_K + i + 1), Double::sum);
        }

        Map<String, Hit> base = new LinkedHashMap<>();
        vec.forEach(h -> base.put(h.chunkId(), h));
        kw.forEach(h -> base.putIfAbsent(h.chunkId(), h));

        List<Hit> fused = rrf.entrySet().stream()
                .filter(e -> base.containsKey(e.getKey()))
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(topK)
                .map(e -> base.get(e.getKey()).withScore(e.getValue()))
                .toList();

        log.debug("retrieve q='{}': vector={}, bm25={}, fused={}", query, vec.size(), kw.size(), fused.size());
        return new DebugResult(vec, kw, fused);
    }

    private List<Hit> vectorHits(String query, int topK, Set<String> sourceFilter) {
        List<Document> docs = vectorStore.similaritySearch(SearchRequest.builder()
                .query(query)
                .topK(topK)
                .similarityThreshold(props.rag().similarityThreshold())
                .build());
        if (docs == null || docs.isEmpty()) return List.of();

        List<Hit> out = new ArrayList<>(docs.size());
        for (Document d : docs) {
            String source = String.valueOf(d.getMetadata().getOrDefault("source", "unknown"));
            if (!match(source, sourceFilter)) continue;
            int seq = d.getMetadata().get("seq") instanceof Number n ? n.intValue() : -1;
            double sim = similarityOf(d);
            out.add(new Hit(d.getId(), source, seq, d.getText(), sim, sim));
        }
        return out;
    }

    private static boolean match(String source, Set<String> filter) {
        return filter == null || filter.isEmpty() || filter.contains(source);
    }

    private static double similarityOf(Document d) {
        Object v = d.getMetadata().get("distance");
        return v instanceof Number n ? 1.0 - n.doubleValue() : 0.0;
    }
}
