package com.example.airag.chatService.controller;

import com.example.airag.chatService.chat.ConversationStore;
import com.example.airag.chatService.client.KnowledgeClient;
import com.example.airag.chatService.service.CitationVerifier;
import com.example.airag.chatService.service.FaithfulnessJudge;
import com.example.airag.chatService.service.RagChatService;
import com.example.airag.chatService.service.RagChatService.RagAnswer;
import com.example.airag.common.dto.AskRequest;
import com.example.airag.common.dto.ScopeResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    private final RagChatService ragChatService;
    private final ConversationStore conversations;
    private final FaithfulnessJudge judge;
    private final CitationVerifier verifier;
    private final KnowledgeClient knowledge;
    private final ObjectMapper objectMapper;
    private final com.example.airag.chatService.cache.AnswerCacheService answerCache;
    private final com.example.airag.chatService.mapper.ChatFeedbackMapper feedbackMapper;
    private final org.springframework.core.env.Environment env;

    public ChatController(RagChatService ragChatService, ConversationStore conversations,
                          FaithfulnessJudge judge, CitationVerifier verifier,
                          KnowledgeClient knowledge, ObjectMapper objectMapper,
                          com.example.airag.chatService.cache.AnswerCacheService answerCache,
                          com.example.airag.chatService.mapper.ChatFeedbackMapper feedbackMapper,
                          org.springframework.core.env.Environment env) {
        this.ragChatService = ragChatService;
        this.conversations = conversations;
        this.judge = judge;
        this.verifier = verifier;
        this.knowledge = knowledge;
        this.objectMapper = objectMapper;
        this.answerCache = answerCache;
        this.feedbackMapper = feedbackMapper;
        this.env = env;
    }

    /**
     * 解析范围：null = 全库。
     * <p>
     * {@code X-User-Scopes} 是网关解出来的角色数据范围（"ALL" 或分类 id 列表），
     * 由 knowledge-service 与用户自选范围取交集——权限在这里生效，不是在页面上藏按钮。
     */
    private Set<String> scope(List<String> sources, String categoryId, String scopesHeader) {
        ScopeResponse r = knowledge.resolveScope(sources, categoryId, parseScopes(scopesHeader));
        return r.docs() == null ? null : Set.copyOf(r.docs());
    }

    /** 把 "id1,id2" 拆成列表；空 / ALL 交给 knowledge 按"不限"处理 */
    private static List<String> parseScopes(String header) {
        if (header == null || header.isBlank()) return null;
        return java.util.Arrays.stream(header.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** 一次请求拿到全部：citations 事件 -> 若干 token -> verify 事件 -> done 事件 */
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> stream(@RequestBody AskRequest req,
                                                @RequestHeader(value = "X-User-Scopes", required = false) String scopes) {
        try {
            Set<String> docs = scope(req.sources(), req.categoryId(), scopes);
            RagAnswer answer = ragChatService.ask(req.question(), docs, req.conversationId(),
                    req.hybrid(), req.rerank());

            ServerSentEvent<String> citations = event("citations",
                    toJson(Map.of("citations", answer.citations())));
            Flux<ServerSentEvent<String>> tokens = answer.stream().map(token -> event("token", token));

            /* 引用校验放在流结束后：它要知道完整正文才能逐句比对。
               Flux.defer 保证上面那串 token 全部发完才执行，别写成直接调用——
               那样会在订阅时就算，此时正文还是空的。 */
            Flux<ServerSentEvent<String>> verify = Flux.defer(() -> {
                CitationVerifier.Result v = answer.verify() == null ? null : answer.verify().get();
                return v == null ? Flux.empty() : Flux.just(event("verify", toJson(v)));
            });

            ServerSentEvent<String> done = event("done", "{}");

            return Flux.concat(Flux.just(citations), tokens, verify, Flux.just(done))
                    .onErrorResume(e -> {
                        log.error("stream failed", e);
                        return Flux.just(event("error", errorJson(e)));
                    });
        } catch (Exception e) {
            log.warn("ask rejected: {}", e.getMessage());
            return Flux.just(event("error", errorJson(e)));
        }
    }

    /** 调试用：只返回引用片段，不调对话模型 */
    @PostMapping("/chat/citations")
    public List<RagChatService.Citation> citations(@RequestBody AskRequest req,
                                                   @RequestHeader(value = "X-User-Scopes", required = false) String scopes) {
        Set<String> docs = scope(req.sources(), req.categoryId(), scopes);
        return ragChatService.ask(req.question(), docs).citations();
    }

    // ------------------------------------------------------------ 答案缓存

    public record WarmRequest(List<String> sources, String categoryId, List<String> questions) {
    }

    private final java.util.concurrent.ExecutorService warmPool =
            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

    /**
     * 预热：把客服首屏那几条固定问题的答案先算出来存进缓存。
     * 异步执行（8 题在本地模型上要好几分钟），接口立刻返回；跑完看日志或 /chat/cache/stats。
     * <p>
     * 为什么要有这个接口而不是"等用户点"：本地推理机一题 20~80s，
     * 缓存不预热的话，第一个点快捷问题的人替所有人等。
     */
    @PostMapping("/chat/cache/warm")
    public Map<String, Object> warm(@RequestBody WarmRequest req,
                                    @RequestHeader(value = "X-User-Scopes", required = false) String scopes) {
        if (req == null || req.questions() == null || req.questions().isEmpty()) {
            throw new IllegalArgumentException("questions 不能为空");
        }
        Set<String> docs = scope(req.sources(), req.categoryId(), scopes);
        List<String> qs = req.questions().stream().filter(q -> q != null && !q.isBlank()).distinct().toList();

        warmPool.submit(() -> {
            long start = System.currentTimeMillis();
            int ok = 0;
            for (String q : qs) {
                try {
                    // blockLast 会一直读到流结束，doOnComplete 里的写缓存因此必然执行
                    ragChatService.ask(q, docs, null, null, null).stream().blockLast();
                    ok++;
                    log.info("cache warm {}/{}: {}", ok, qs.size(), q);
                } catch (Exception e) {
                    log.warn("cache warm failed on '{}': {}", q, e.getMessage());
                }
            }
            log.info("cache warm finished: {}/{} in {}s", ok, qs.size(),
                    (System.currentTimeMillis() - start) / 1000);
        });

        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("status", "STARTED");
        body.put("count", qs.size());
        body.put("message", "后台逐题生成，约 " + qs.size() * 30 + "s；进度看 chat-service 日志");
        return body;
    }

    @GetMapping("/chat/cache/stats")
    public Map<String, Object> cacheStats() {
        return answerCache.stats();
    }

    /** 清缓存：带 categoryId 只清那一类，不带清全部。文档更新后缓存本来就会按版本自动失效，这个是应急口 */
    @DeleteMapping("/chat/cache")
    public Map<String, Object> clearCache(@RequestParam(required = false) String categoryId,
                                          @RequestHeader(value = "X-User-Scopes", required = false) String scopes) {
        Set<String> docs = categoryId == null ? null : scope(null, categoryId, scopes);
        int removed = answerCache.clear(docs == null || docs.isEmpty() ? null
                : com.example.airag.chatService.cache.AnswerCacheService.scopeKey(docs));
        return Map.of("removed", removed);
    }

    @GetMapping("/chat/history")
    public Map<String, Object> history(@RequestParam String conversationId) {
        var list = conversations.history(conversationId);
        return Map.of("conversationId", conversationId, "count", list.size(), "messages", list);
    }

    @DeleteMapping("/chat/history")
    public Map<String, Object> clearHistory(@RequestParam String conversationId) {
        int before = conversations.history(conversationId).size();
        conversations.clear(conversationId);
        return Map.of("ok", true, "removed", before);
    }

    public record JudgeRequest(String answer, List<FaithfulnessJudge.Snippet> citations) {
    }

    @PostMapping("/chat/faithfulness")
    public FaithfulnessJudge.JudgeResult faithfulness(@RequestBody JudgeRequest req) {
        return judge.judge(req.answer(), req.citations());
    }

    public record VerifyRequest(String answer, List<FaithfulnessJudge.Snippet> citations) {
    }

    /** 纯字符串的引用校验：不调模型、毫秒级返回，可单独用（评测、CI、排障） */
    @PostMapping("/chat/verify")
    public CitationVerifier.Result verify(@RequestBody VerifyRequest req) {
        List<RagChatService.Citation> refs = req.citations() == null ? List.of()
                : req.citations().stream()
                .map(s -> new RagChatService.Citation(s.source(), null, s.text(), 0))
                .toList();
        return verifier.verify(req.answer(), refs);
    }

    /*
     * 同步问答 RPC 只有一份，在 InternalRpcController（/internal/ask）。
     * 这里原有一个 @PostMapping("/internal/ask")，实际映射到 /api/internal/ask，
     * 既不在网关路由表里，又和 InternalRpcController 的实现重复（两处超时还不同：90s vs 120s），
     * 属于"看起来能用、实际没人调"的僵尸接口，已删除。
     */

    // ------------------------------------------------------------ 运行信息

    /**
     * 首页"运行信息"卡片的数据源。
     * <p>
     * 以前这块是写死的静态文案，接内网 Ollama 之后还在显示 DeepSeek Chat / bge-m3，
     * 与实际跑的模型完全不是一回事。现在一律从配置读，读不到就留空让前端显示 --。
     */
    @GetMapping("/chat/runtime")
    public Map<String, Object> runtime() {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("model", env.getProperty("spring.ai.openai.chat.options.model", "unknown"));
        body.put("baseUrl", maskHost(env.getProperty("spring.ai.openai.base-url", "")));
        body.put("maxTokens", env.getProperty("spring.ai.openai.chat.options.max-tokens", ""));
        body.put("ctxBudgetChars", env.getProperty("app.rag.context-budget-chars", ""));
        body.put("chunkBudgetChars", env.getProperty("app.rag.chunk-budget-chars", ""));
        body.put("topK", env.getProperty("app.rag.top-k", ""));
        body.put("minSimilarity", env.getProperty("app.rag.min-similarity", ""));
        body.put("hybrid", env.getProperty("app.rag.hybrid-enabled", Boolean.class, false));
        body.put("rerank", env.getProperty("app.rag.rerank-enabled", Boolean.class, false));
        body.put("expand", env.getProperty("app.rag.expand-enabled", Boolean.class, true));
        body.put("cacheEnabled", env.getProperty("app.rag.answer-cache-enabled", Boolean.class, true));
        body.put("cacheTtlMinutes", env.getProperty("app.rag.answer-cache-ttl-minutes", ""));
        return body;
    }

    /** 只暴露主机名，别把内网完整地址画在页面上 */
    private static String maskHost(String url) {
        if (url == null || url.isBlank()) return "";
        try {
            java.net.URI u = java.net.URI.create(url);
            return u.getHost() == null ? url : u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
        } catch (Exception e) {
            return url;
        }
    }

    // ------------------------------------------------------------ 赞 / 踩

    public record FeedbackRequest(String conversationId, String question, String answer,
                                  String vote, String comment, String traceId) {
    }

    /**
     * 点赞/点踩落库。同一会话同一问题重复点，覆盖上一次（前端也是这个语义，切票会重发）。
     */
    @PostMapping("/chat/feedback")
    public Map<String, Object> feedback(@RequestBody FeedbackRequest req,
                                        @RequestHeader(value = "X-User-Id", required = false) String uid) {
        if (req == null || req.vote() == null
                || !("UP".equalsIgnoreCase(req.vote()) || "DOWN".equalsIgnoreCase(req.vote()))) {
            throw new IllegalArgumentException("vote 只能是 UP 或 DOWN");
        }
        String vote = req.vote().toUpperCase();
        String conv = req.conversationId() == null ? "" : req.conversationId();
        String q = req.question() == null ? "" : req.question();

        var existing = feedbackMapper.selectOne(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<com.example.airag.chatService.entity.ChatFeedback>()
                .eq("conversation_id", conv).eq("question", q).last("limit 1"));
        com.example.airag.chatService.entity.ChatFeedback row = existing == null
                ? com.example.airag.chatService.entity.ChatFeedback.builder()
                .conversationId(conv).question(q).createdAt(java.time.Instant.now()).build()
                : existing;
        row.setVote(vote);
        row.setHelpful("UP".equals(vote));
        row.setAnswerDigest(digest(req.answer()));
        row.setComment(req.comment());
        row.setTraceId(req.traceId());
        if (uid != null && !uid.isBlank()) {
            try {
                row.setUserId(Long.parseLong(uid.trim()));
            } catch (NumberFormatException ignore) {
                // 头被改坏就当匿名，不因为一个头把反馈丢了
            }
        }
        if (row.getId() == null) {
            feedbackMapper.insert(row);
        } else {
            feedbackMapper.updateById(row);
        }
        return Map.of("ok", true, "id", row.getId(), "vote", vote);
    }

    /** 反馈统计：近 N 天按票型计数 + 最近被踩的问题（运营补知识的入口） */
    @GetMapping("/chat/feedback/stats")
    public Map<String, Object> feedbackStats(@RequestParam(defaultValue = "30") int days) {
        java.time.Instant since = java.time.Instant.now().minusSeconds(Math.max(1, days) * 86400L);
        var all = feedbackMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<com.example.airag.chatService.entity.ChatFeedback>()
                .ge("created_at", java.sql.Timestamp.from(since))
                .orderByDesc("created_at"));
        long up = all.stream().filter(f -> "UP".equals(f.getVote())).count();
        long down = all.stream().filter(f -> "DOWN".equals(f.getVote())).count();
        List<Map<String, Object>> recentDown = all.stream()
                .filter(f -> "DOWN".equals(f.getVote()))
                .limit(10)
                .map(f -> {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("question", f.getQuestion());
                    m.put("comment", f.getComment());
                    m.put("conversationId", f.getConversationId());
                    m.put("createdAt", f.getCreatedAt());
                    return m;
                }).toList();
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("days", days);
        body.put("up", up);
        body.put("down", down);
        body.put("total", all.size());
        body.put("recentDown", recentDown);
        return body;
    }

    /** 答案摘要只留指纹：正文可能很长，统计不需要原文 */
    private static String digest(String answer) {
        if (answer == null || answer.isBlank()) return "";
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(answer.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < 8; i++) hex.append(String.format("%02x", d[i]));
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(answer.hashCode());
        }
    }

    private static ServerSentEvent<String> event(String name, String data) {
        return ServerSentEvent.<String>builder().event(name).data(data).build();
    }

    private String toJson(Object o) {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }

    private String errorJson(Throwable e) {
        String raw = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        String friendly = raw;
        if (raw.contains("401") || raw.contains("invalid_api_key") || raw.contains("Token is invalid")) {
            friendly = "鉴权失败：请检查 DEEPSEEK_API_KEY 或 SILICONFLOW_API_KEY 是否正确。";
        } else if (raw.contains("429")) {
            friendly = "请求过于频繁（429），请稍后重试。";
        } else if (raw.contains("embeddings")) {
            friendly = "向量化服务调用失败，请检查 embedding 配置： " + raw;
        } else if (raw.contains("Connection refused") || raw.contains("connect timed out")) {
            friendly = "无法连接模型服务，请检查网络或代理设置。";
        }
        return toJson(Map.of("message", friendly));
    }
}
