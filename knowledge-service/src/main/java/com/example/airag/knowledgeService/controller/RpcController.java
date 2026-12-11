package com.example.airag.knowledgeService.controller;

import com.example.airag.common.dto.HitDto;
import com.example.airag.common.dto.RetrieveRequest;
import com.example.airag.common.dto.RetrieveResponse;
import com.example.airag.common.dto.ScopeRequest;
import com.example.airag.common.dto.ScopeResponse;
import com.example.airag.knowledgeService.entity.KbSource;
import com.example.airag.knowledgeService.mapper.KbSourceMapper;
import com.example.airag.knowledgeService.retrieval.HybridRetriever;
import com.example.airag.knowledgeService.retrieval.HybridRetriever.Hit;
import com.example.airag.knowledgeService.retrieval.RerankService;
import com.example.airag.knowledgeService.service.IngestService;
import com.example.airag.knowledgeService.service.kb.KbScopeResolver;
import com.example.airag.knowledgeService.store.Chunk;
import com.example.airag.knowledgeService.store.IndexStore;
import com.example.airag.knowledgeService.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 内部检索 RPC：chat-service / eval-service 通过它取数。
 * 只有 knowledge-service 读写向量索引，其它服务不碰数据库里的索引表。
 */
@RestController
@RequestMapping("/internal")
public class RpcController {

    private static final Logger log = LoggerFactory.getLogger(RpcController.class);

    private final HybridRetriever retriever;
    private final RerankService rerankService;
    private final IndexStore indexStore;
    private final IngestService ingestService;
    private final AppProperties props;
    private final KbScopeResolver scopeResolver;
    private final KbSourceMapper sourceMapper;

    public RpcController(HybridRetriever retriever, RerankService rerankService,
                         IndexStore indexStore, IngestService ingestService, AppProperties props,
                         KbScopeResolver scopeResolver, KbSourceMapper sourceMapper) {
        this.retriever = retriever;
        this.rerankService = rerankService;
        this.indexStore = indexStore;
        this.ingestService = ingestService;
        this.props = props;
        this.scopeResolver = scopeResolver;
        this.sourceMapper = sourceMapper;
    }

    /** 核心检索 RPC：召回 → （重排）→ 截断，返回 topK 命中 */
    @PostMapping("/retrieve")
    public RetrieveResponse retrieve(@RequestBody RetrieveRequest req) {
        if (req == null || req.query() == null || req.query().isBlank()) {
            throw new IllegalArgumentException("query 不能为空");
        }
        // debug 只跑一次：原实现先 retrieve 再 debug，同一个 query 被完整检索了两遍
        if (req.debug()) {
            var d = retriever.debug(req.query(), req.topK(), req.sources());
            List<Hit> hits = req.hybrid() ? d.fused() : d.vector();
            return new RetrieveResponse(toDto(hits.stream().limit(req.topK()).toList()),
                    toDto(d.vector()), toDto(d.bm25()), toDto(d.fused()),
                    ingestService.totalChunks());
        }

        int candidateK = Math.max(req.topK(), props.rag().candidateK());
        List<Hit> hits = retriever.retrieve(req.query(), candidateK, req.sources(), req.hybrid());
        if (hits.isEmpty()) {
            return RetrieveResponse.of(List.of(), ingestService.totalChunks());
        }

        // 重排：candidateK 召回后压到 topK
        if (req.rerank() && hits.size() > 1) {
            List<RerankService.Result> order = rerankService.rerank(
                    req.query(), hits.stream().map(Hit::text).toList(),
                    Math.min(req.topK(), props.rag().rerankTopN()));
            List<Hit> out = new ArrayList<>(order.size());
            for (RerankService.Result r : order) {
                if (r.index() < 0 || r.index() >= hits.size()) continue;
                out.add(hits.get(r.index()).withScore(r.score()));
            }
            if (!out.isEmpty()) hits = out;
        }
        List<HitDto> dto = toDto(hits.stream().limit(req.topK()).toList());
        return RetrieveResponse.of(dto, ingestService.totalChunks());
    }

    @GetMapping("/documents")
    public Map<String, Integer> documents() {
        return ingestService.documents();
    }

    @GetMapping("/stats")
    public Map<String, Object> stats() {
        return Map.of("totalChunks", ingestService.totalChunks());
    }

    /**
     * 索引版本号：给 chat-service 的答案缓存做失效依据。
     * <p>
     * 用 totalChunks 是不够的——同一篇文档改了内容、片数可能不变，缓存就会一直返回旧答案。
     * 这里把每个源的 hash 拼起来做摘要，文档一改版本就变，缓存自然失效；
     * 源数量是个位数，整表扫一遍的成本可以忽略。
     */
    @GetMapping("/version")
    public Map<String, String> version() {
        List<KbSource> sources = sourceMapper.selectList(null);
        StringBuilder raw = new StringBuilder();
        sources.stream()
                .sorted(java.util.Comparator.comparing(KbSource::getSource))
                .forEach(s -> raw.append(s.getSource()).append(':').append(s.getHash())
                        .append(':').append(s.getChunks()).append('|'));
        raw.append('#').append(ingestService.totalChunks());
        return Map.of("version", md5(raw.toString()));
    }

    private static String md5(String s) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("MD5")
                    .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(d.length * 2);
            for (byte b : d) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }

    /** Agent 的 get_chunk 工具：按 id 取正文 */
    @GetMapping("/chunks/{id}")
    public Map<String, Object> chunk(@PathVariable String id) {
        Chunk c = indexStore.chunkById(id);
        if (c == null) return Map.of("found", false);
        return Map.of("found", true, "id", c.id(), "source", c.source(),
                "seq", c.seq(), "text", c.text());
    }

    /** 关键词（BM25）召回：短查询拯救，与向量召回互补 */
    @PostMapping("/keyword")
    public List<HitDto> keyword(@RequestBody RetrieveRequest req) {
        if (req == null || req.query() == null || req.query().isBlank()) {
            throw new IllegalArgumentException("query 不能为空");
        }
        return toDto(retriever.keywordHits(req.query(), req.topK(), req.sources()));
    }

    /** 范围解析：chat-service 的 sources/categoryId 在这里翻译成文档名（分类数据归 knowledge 所有） */
    @PostMapping("/scope/resolve")
    public ScopeResponse resolveScope(@RequestBody ScopeRequest req) {
        try {
            KbScopeResolver.Scope scope = scopeResolver.resolve(
                    req.sources(), req.categoryId(), req.allowedCategories());
            return scope.isAll() ? ScopeResponse.ALL
                    : new ScopeResponse(List.copyOf(scope.docs()), scope.label());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
    }

    /**
     * 运行期检索开关：评测服务切换消融组用。
     * <p>
     * 原实现还有一个 {@code GET /internal/chunks} 全量返回所有切片正文（无分页、无上限，
     * 354 片 ≈ 300KB 一次吐出），但调用方从未实现，属于只暴露风险不产生价值的接口，已移除；
     * 需要正文请走 {@code /internal/chunks/{id}}。
     */
    @GetMapping("/flags")
    public Map<String, Object> flags() {
        return Map.of("hybridWeight", retriever.bm25Weight());
    }

    @PostMapping("/flags")
    public Map<String, Object> setFlags(@RequestParam(required = false) Double bm25Weight) {
        if (bm25Weight != null) retriever.setBm25Weight(bm25Weight);
        return Map.of("hybridWeight", retriever.bm25Weight());
    }

    private static List<HitDto> toDto(List<Hit> hits) {
        return hits.stream().map(h -> new HitDto(
                h.chunkId(), h.source(), h.seq(), h.text(), h.similarity(), h.score())).toList();
    }
}
