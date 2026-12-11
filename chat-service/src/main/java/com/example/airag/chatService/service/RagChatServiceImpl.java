package com.example.airag.chatService.service;

import com.example.airag.chatService.cache.AnswerCacheService;
import com.example.airag.chatService.chat.ConversationStore;
import com.example.airag.chatService.chat.QueryRewriter;
import com.example.airag.chatService.chat.Router;
import com.example.airag.chatService.client.KnowledgeClient;
import com.example.airag.chatService.config.AppProperties;
import com.example.airag.chatService.prompt.PromptRegistry;
import com.example.airag.chatService.retrieval.ContextAssembler;
import com.example.airag.chatService.retrieval.QueryExpander;
import com.example.airag.chatService.trace.Trace;
import com.example.airag.chatService.trace.TraceWriter;
import com.example.airag.common.dto.HitDto;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** 检索 + 生成编排实现 */
@Service
public class RagChatServiceImpl implements RagChatService {

    private static final Logger log = LoggerFactory.getLogger(RagChatServiceImpl.class);

    private static final String PROMPT_SYSTEM = "answer.system.zh.v2";
    private static final String PROMPT_USER = "answer.user.zh.v1";
    private static final double RELATIVE_FLOOR = 0.85;

    private static final String CHAT_REPLY =
            "我是这个知识库的问答助手，只回答文档里写的内容。"
                    + "你可以问我产品保修、NAS 部署这类具体问题——提问区在下方输入框，上传文档请到「文档入库」页。";

    /** 召回分数不够时的拒答话术。含"没有找到"，CitationVerifier 会判成 refusal 而不是幻觉 */
    private static final String REFUSAL =
            "知识库里没有找到与这个问题相关的依据，我先不回答，以免给你错误的信息。";

    private final ChatClient chatClient;
    private final KnowledgeClient knowledge;
    private final RuntimeFlags flags;
    private final AppProperties props;
    private final PromptRegistry prompts;
    private final ConversationStore conversations;
    private final TraceWriter traces;
    private final Router router;
    private final QueryRewriter rewriter;
    private final QueryExpander expander;
    private final ContextAssembler assembler;
    private final CitationVerifier verifier;
    private final AnswerCacheService cache;

    /** 库外判定：向量相似度低于这个值，且 BM25 也没捞到东西，就判定"知识库里没有" */
    private final double minSimilarity;
    /** BM25 豁免线：字面命中够强说明用户问的确实是库里的词，即使向量分低也放行 */
    private final double minBm25;
    /** 召回为空时是否换说法再查。本地小模型上这一跳要 30~80s，默认给外网 API 开着 */
    private final boolean expandEnabled;

    public RagChatServiceImpl(ChatClient chatClient, KnowledgeClient knowledge, RuntimeFlags flags,
                              AppProperties props, PromptRegistry prompts, ConversationStore conversations,
                              TraceWriter traces, Router router, QueryRewriter rewriter,
                              QueryExpander expander, ContextAssembler assembler,
                              CitationVerifier verifier, AnswerCacheService cache,
                              @Value("${app.rag.min-similarity:0.0}") double minSimilarity,
                              @Value("${app.rag.min-bm25:6.0}") double minBm25,
                              @Value("${app.rag.expand-enabled:true}") boolean expandEnabled) {
        this.chatClient = chatClient;
        this.knowledge = knowledge;
        this.flags = flags;
        this.props = props;
        this.prompts = prompts;
        this.conversations = conversations;
        this.traces = traces;
        this.router = router;
        this.rewriter = rewriter;
        this.expander = expander;
        this.assembler = assembler;
        this.verifier = verifier;
        this.cache = cache;
        this.minSimilarity = minSimilarity;
        this.minBm25 = minBm25;
        this.expandEnabled = expandEnabled;
    }

    @Override
    public RagAnswer ask(String question) {
        return ask(question, null, null, null, null);
    }

    @Override
    public RagAnswer ask(String question, Set<String> sources) {
        return ask(question, sources, null, null, null);
    }

    @Override
    public RagAnswer ask(String question, Set<String> sources, String conversationId) {
        return ask(question, sources, conversationId, null, null);
    }

    @Override
    public RagAnswer ask(String question, Set<String> sources, String conversationId,
                         Boolean hybridOverride, Boolean rerankOverride) {
        String q = normalize(question);
        Trace trace = new Trace(UUID.randomUUID().toString().substring(0, 8), conversationId, q);
        int candidateK = Math.max(props.rag().candidateK(), props.rag().topK());
        boolean hybrid = hybridOverride != null ? hybridOverride : flags.hybrid();
        boolean rerank = rerankOverride != null ? rerankOverride : flags.rerank();

        // 0) 答案缓存：放在路由之前。
        //    固定问题命中缓存时不该再为"要不要查资料"付一次模型调用的钱——
        //    本地 7B 上那次意图分类实测要 70 秒，比缓存本身（22ms）贵三个数量级。
        String scopeKey = AnswerCacheService.scopeKey(sources);
        String kbVersion = null;
        boolean scoped = sources != null && !sources.isEmpty();
        if (scoped && cache.enabled()) {
            kbVersion = knowledge.version();
            var hit = cache.lookup(scopeKey, q, kbVersion);
            if (hit.isPresent()) {
                return cached(hit.get(), trace, q, conversationId);
            }
        }

        // 0.5) 路由（范围已收敛时只走规则，不调模型）
        Router.Route route = router.route(q, scoped);
        trace.step("route", q.length() + "B", route.intent() + "/" + route.source() + "/" + route.reason());
        if (!route.needRetrieval()) {
            String reply = CHAT_REPLY;
            trace.step("answer", "chat-fast-path", reply.length() + " chars");
            traces.write(trace);
            conversations.appendTurn(conversationId, q, reply);
            return new RagAnswer(Flux.just(reply), List.of());
        }

        // 0.6) 查询改写
        QueryRewriter.Result rw = rewriter.rewrite(q, conversations.history(conversationId));
        String searchQuery = rw.question();
        trace.step("rewrite", rw.rewritten() ? q + " → " + searchQuery : q, rw.reason());

        // 1) 召回（RPC）。重排一并在这一次调用里做：
        // 原实现先取一轮不重排的候选，再带着 rerank=true 重取一次，
        // 等于对同一个 query 做了两遍 embedding + 两遍检索，纯浪费一次上游调用。
        List<HitDto> hits = knowledge.retrieveHits(searchQuery, candidateK, sources, hybrid, rerank);
        trace.step("retrieve", "k=" + candidateK + " hybrid=" + hybrid + " rerank=" + rerank,
                hits.size() + " hits");

        // 1.1) 空召回 → 换说法再查（只在显式开启时做：本地小模型上这一跳要几十秒）
        if (hits.isEmpty() && expandEnabled) {
            List<String> variants = expander.expand(searchQuery);
            if (!variants.isEmpty()) {
                List<List<HitDto>> lists = new ArrayList<>();
                lists.add(hits);
                for (String v : variants) {
                    lists.add(knowledge.retrieveHits(v, candidateK, sources, hybrid, false));
                }
                hits = fuseByRrf(lists, candidateK);
                trace.step("expand", variants, hits.size() + " hits after fusion");
            }
        }

        // 1.2) 库外判定 + 短查询拯救
        //     原来的实现只对"≤6 字且相似度 <0.55"补一路 BM25；换成本地模型后，
        //     把这段升级成统一入口：分数不够时先用 BM25 确认一遍，确实捞不到才拒答。
        //     这样做的好处是拒答不花模型调用——库外问题从"折腾 30~80s 再瞎答"变成毫秒级兜底。
        double top = maxSimilarity(hits);
        if (top < minSimilarity) {
            List<HitDto> kw = knowledge.keyword(searchQuery, candidateK, sources);
            double kwTop = kw.stream().mapToDouble(HitDto::score).max().orElse(0);
            if (!kw.isEmpty() && kwTop >= minBm25) {
                hits = fuseByRrf(List.of(kw, hits), candidateK);
                trace.step("keyword", searchQuery,
                        String.format("vec=%.3f 低于 %.2f，bm25=%.2f 达豁免线，fused=%d",
                                top, minSimilarity, kwTop, hits.size()));
            } else {
                return refuse(trace, q, conversationId,
                        String.format("vec=%.3f<%.2f 且 bm25=%.2f<%.2f", top, minSimilarity, kwTop, minBm25));
            }
        } else if (searchQuery.length() <= 6 && top < 0.55) {
            List<HitDto> kw = knowledge.keyword(searchQuery, candidateK, sources);
            if (!kw.isEmpty()) {
                hits = fuseByRrf(List.of(kw, hits), candidateK);
                trace.step("keyword", searchQuery, kw.size() + " kw hits, fused=" + hits.size());
            }
        }

        // 1.5) 兜底：确实什么都没有
        if (hits.isEmpty()) {
            return refuse(trace, q, conversationId, "召回为空");
        }

        // 2) 重排已在第 1 步随召回一起完成（rerank=true 时 knowledge-service 内部精排）
        List<HitDto> ranked = hits;

        // 3) 相对过滤（重排分支不再叠加：cross-encoder 分数与向量相似度不可比）
        List<HitDto> kept;
        if (rerank) {
            kept = ranked.stream().limit(props.rag().topK()).toList();
        } else {
            double max = ranked.stream().mapToDouble(HitDto::score).max().orElse(0);
            double floor = max * RELATIVE_FLOOR;
            kept = ranked.stream().filter(h -> h.score() >= floor).limit(props.rag().topK()).toList();
        }
        if (kept.isEmpty()) {
            return noAnswer(trace, "资料中未找到相关内容，请补充相关文档后再试。");
        }
        trace.step("filter", "topK=" + props.rag().topK(), kept.size() + " kept");

        // 3.5) 上下文装配
        ContextAssembler.Result packed = assembler.pack(kept);
        List<HitDto> ctxHits = packed.hits();
        trace.step("assemble", kept.size() + " pieces",
                ctxHits.size() + " blocks, " + packed.beforeChars() + "→" + packed.afterChars() + " chars");

        boolean useRerankScore = rerank;
        List<Citation> citations = ctxHits.stream()
                .map(h -> new Citation(h.source(), h.chunkId(), h.text(),
                        useRerankScore ? h.score() : h.similarity()))
                .toList();

        ctxHits.forEach(h -> log.info("hit source={} seq={} similarity={} score={} chars={}",
                h.source(), h.seq(), String.format("%.3f", h.similarity()),
                String.format("%.3f", h.score()), h.text().length()));

        // 4) 生成（流式）
        String context = buildContext(ctxHits);
        String system = prompts.render(PROMPT_SYSTEM, Map.of());
        String userMessage = prompts.render(PROMPT_USER, Map.of("context", context, "question", q));
        trace.step("prompt", PROMPT_SYSTEM, "system=" + system.length() + "B user=" + userMessage.length() + "B");

        StringBuilder acc = new StringBuilder();
        // 引用校验必须在流结束后做（那时才有完整正文），结果用 AtomicReference 带出去，
        // 由 controller 在 done 之前补一个 verify 事件
        AtomicReference<CitationVerifier.Result> verified = new AtomicReference<>();
        List<Citation> finalCitations = citations;
        String cacheScope = scopeKey;
        String cacheVersion = kbVersion;
        boolean cacheable = sources != null && !sources.isEmpty() && cache.enabled();

        Flux<String> stream = chatClient.prompt()
                .system(system)
                .user(userMessage)
                .stream()
                .content()
                .doOnNext(acc::append)
                .doOnComplete(() -> {
                    trace.step("llm", null, acc.length() + " chars");
                    CitationVerifier.Result v = verifier.verify(acc.toString(), finalCitations);
                    verified.set(v);
                    trace.step("verify", "citations=" + finalCitations.size(),
                            String.format("supported=%d weak=%d nocite=%d fabricated=%d hallucination=%s",
                                    v.supported, v.weak, v.nocite,
                                    v.fabricatedCites.size(), v.hallucinationRate));
                    traces.write(trace);
                    conversations.appendTurn(conversationId, q, acc.toString());
                    // 只缓存"有引用、且不是拒答"的正常答案：拒答本身是毫秒级，没必要留，
                    // 而带编造引用的答案更不能被缓存固化下来
                    if (cacheable && v.refusal == 0 && v.fabricatedCites.isEmpty()) {
                        cache.save(cacheScope, q, acc.toString(), finalCitations, cacheVersion);
                    }
                });

        return new RagAnswer(stream, citations, acc::toString, verified::get);
    }

    private double maxSimilarity(List<HitDto> hits) {
        return hits.stream().mapToDouble(HitDto::similarity).max().orElse(0);
    }

    /** 多路结果按排名做 RRF 融合（不同 query 的相似度不可比，只取排名） */
    private List<HitDto> fuseByRrf(List<List<HitDto>> lists, int topK) {
        Map<String, Double> score = new HashMap<>();
        Map<String, HitDto> byId = new LinkedHashMap<>();
        for (List<HitDto> list : lists) {
            for (int i = 0; i < list.size(); i++) {
                HitDto h = list.get(i);
                score.merge(h.chunkId(), 1.0 / (60 + i + 1), Double::sum);
                byId.putIfAbsent(h.chunkId(), h);
            }
        }
        return score.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(topK)
                .map(e -> byId.get(e.getKey()).withScore(e.getValue()))
                .toList();
    }

    private RagAnswer noAnswer(Trace trace, String message) {
        trace.step("answer", "no-context", message);
        traces.write(trace);
        return new RagAnswer(Flux.just(message), List.of());
    }

    /** 库外问题：不调模型，直接给拒答话术 + 拒答判定，前端据此挂"转人工"卡片 */
    private RagAnswer refuse(Trace trace, String question, String conversationId, String why) {
        CitationVerifier.Result v = verifier.verify(REFUSAL, List.of());
        trace.step("refuse", why, REFUSAL);
        traces.write(trace);
        conversations.appendTurn(conversationId, question, REFUSAL);
        return new RagAnswer(Flux.just(REFUSAL), List.of(), () -> REFUSAL, () -> v);
    }

    /** 缓存命中：整段一次发出（前端按 token 拼，天然兼容），校验结果现算——纯 CPU，毫秒级 */
    private RagAnswer cached(AnswerCacheService.Entry entry, Trace trace, String question,
                             String conversationId) {
        CitationVerifier.Result v = verifier.verify(entry.answer(), entry.citations());
        trace.step("cache", "hit", entry.answer().length() + " chars");
        traces.write(trace);
        conversations.appendTurn(conversationId, question, entry.answer());
        return new RagAnswer(Flux.just(entry.answer()), entry.citations(),
                entry::answer, () -> v);
    }

    private String normalize(String question) {
        if (question == null || question.isBlank()) throw new IllegalArgumentException("问题不能为空");
        String q = question.strip();
        int max = props.rag().maxQuestionLength();
        if (q.length() > max) throw new IllegalArgumentException("问题过长，最多 " + max + " 字");
        return q;
    }

    private String buildContext(List<HitDto> hits) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < hits.size(); i++) {
            HitDto h = hits.get(i);
            sb.append('[').append(i + 1).append("] 来源：").append(h.source()).append('\n')
                    .append(h.text()).append("\n\n");
        }
        return sb.toString();
    }
}
