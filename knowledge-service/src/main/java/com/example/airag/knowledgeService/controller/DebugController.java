package com.example.airag.knowledgeService.controller;

import com.example.airag.knowledgeService.retrieval.HybridRetriever;
import com.example.airag.knowledgeService.retrieval.HybridRetriever.DebugResult;
import com.example.airag.knowledgeService.retrieval.HybridRetriever.Hit;
import com.example.airag.knowledgeService.retrieval.RuntimeFlags;
import com.example.airag.knowledgeService.service.kb.KbScopeResolver;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 检索调试台。这是调参和评测的唯一入口：
 * 一次看到"向量命中 / BM25 命中 / 融合后"三段，才能判断问题出在召回还是排序。
 */
@RestController
@RequestMapping("/api/kb")
public class DebugController {

    private final HybridRetriever retriever;
    private final RuntimeFlags flags;
    private final KbScopeResolver scopeResolver;

    public DebugController(HybridRetriever retriever, RuntimeFlags flags, KbScopeResolver scopeResolver) {
        this.retriever = retriever;
        this.flags = flags;
        this.scopeResolver = scopeResolver;
    }

    @GetMapping("/debug/retrieve")
    public Map<String, Object> retrieve(@RequestParam String q,
                                        @RequestParam(required = false) List<String> sources,
                                        @RequestHeader(value = "X-User-Scopes", required = false) String scopes) {
        Set<String> filter = sources == null || sources.isEmpty() ? null : java.util.LinkedHashSet.newLinkedHashSet(sources.size());
        if (filter != null) filter.addAll(sources);
        // 调试台同样受数据范围约束：否则"看不见的文档"能在这里被一条条试出来
        if (scopes != null && !scopes.isBlank()) {
            List<String> allowed = Arrays.stream(scopes.split(","))
                    .map(String::trim).filter(s -> !s.isEmpty()).toList();
            boolean unrestricted = allowed.isEmpty() || allowed.stream().anyMatch("ALL"::equalsIgnoreCase);
            if (!unrestricted) {
                Set<String> docs = scopeResolver.docsOfCategories(allowed);
                if (filter == null) {
                    filter = docs;
                } else {
                    filter.retainAll(docs);
                }
                if (filter.isEmpty()) {
                    throw new IllegalArgumentException("当前角色的数据范围里没有可检索文档");
                }
            }
        }
        DebugResult d = retriever.debug(q.trim(), 20, filter);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", q);
        body.put("hybridEnabled", flags.hybrid());
        body.put("rerankEnabled", flags.rerank());
        body.put("vector", brief(d.vector()));
        body.put("bm25", brief(d.bm25()));
        body.put("fused", brief(d.fused()));
        return body;
    }

    @GetMapping("/flags")
    public Map<String, Object> flags() {
        return Map.of("hybrid", flags.hybrid(), "rerank", flags.rerank(),
                "bm25Weight", retriever.bm25Weight());
    }

    /** 运行期切换开关：消融实验和手工对比都靠它，不用重启服务 */
    @PostMapping("/flags")
    public Map<String, Object> setFlags(@RequestParam(required = false) Boolean hybrid,
                                        @RequestParam(required = false) Boolean rerank) {
        flags.set(hybrid != null ? hybrid : flags.hybrid(),
                rerank != null ? rerank : flags.rerank());
        return Map.of("hybrid", flags.hybrid(), "rerank", flags.rerank(),
                "bm25Weight", retriever.bm25Weight());
    }

    /**
     * BM25 权重调参口。配合 scripts/bm25-sweep.js 做网格搜索：
     * 每换一个权重，用同一套评测集算 Recall@5，选曲线的平台区而不是最高点（抗过拟合）。
     */
    @PostMapping("/bm25-weight")
    public Map<String, Object> setBm25Weight(@RequestParam double w) {
        retriever.setBm25Weight(w);
        return Map.of("bm25Weight", retriever.bm25Weight());
    }

    /** 只回摘要（前 80 字），避免调试接口一次吐出几十 KB */
    private static List<Map<String, Object>> brief(List<Hit> hits) {
        return hits.stream().map(h -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("source", h.source());
            m.put("seq", h.seq());
            m.put("similarity", round(h.similarity()));
            m.put("score", round(h.score()));
            String preview = h.text().replaceAll("\\s+", " ");
            m.put("preview", preview.substring(0, Math.min(80, preview.length())));
            return m;
        }).collect(Collectors.toList());
    }

    private static double round(double v) {
        return Math.round(v * 1000.0) / 1000.0;
    }
}
