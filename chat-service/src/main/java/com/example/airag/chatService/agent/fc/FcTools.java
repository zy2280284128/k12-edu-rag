package com.example.airag.chatService.agent.fc;

import com.example.airag.chatService.client.KnowledgeClient;
import com.example.airag.chatService.service.RagChatService.Citation;
import com.example.airag.chatService.service.RuntimeFlags;
import com.example.airag.common.dto.HitDto;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 原生 function calling 版工具集：每请求 new 一个实例，取数经 KnowledgeClient RPC。 */
public class FcTools {

    private static final int MAX_CALLS = 5;
    private static final int SNIPPET_MAX = 500;
    private static final int FULL_MAX = 1200;
    private static final String OVER_LIMIT =
            "工具调用次数已达上限（5 次），请直接根据已获得的信息作答，不要再调用工具。";

    private final KnowledgeClient knowledge;
    private final RuntimeFlags flags;
    private final Set<String> scope;
    private final Map<String, Integer> labelOf = new LinkedHashMap<>();
    private final Map<String, HitDto> hitOf = new LinkedHashMap<>();
    private final List<Map<String, Object>> calls = new ArrayList<>();

    public FcTools(KnowledgeClient knowledge, RuntimeFlags flags, Set<String> scope) {
        this.knowledge = knowledge;
        this.flags = flags;
        this.scope = scope;
    }

    private boolean allowed(String source) {
        return scope == null || (source != null && scope.contains(source));
    }

    @Tool(name = "search_kb", description = "按语义检索内部知识库，适合查具体事实、参数、流程、方案对比")
    public String searchKb(
            @ToolParam(description = "检索词，尽量用具体名词或编号") String query,
            @ToolParam(required = false, description = "返回几条，默认 4，最多 4") Integer topK) {
        if (!allow("search_kb", query)) return OVER_LIMIT;
        int k = topK == null ? 4 : Math.max(1, Math.min(4, topK));
        List<HitDto> hits = knowledge.retrieveHits(query, Math.max(12, k), scope, flags.hybrid(), false);
        if (hits.isEmpty()) return "检索 \"" + query + "\" 没有命中任何片段。可以换一个更具体的关键词再试。";
        StringBuilder sb = new StringBuilder("检索 \"" + query + "\" 命中 " + hits.size() + " 片，最相关的 " + k + " 片：\n\n");
        hits.stream().limit(k).forEach(h -> {
            int label = label(h);
            String text = h.text().replaceAll("\\s+", " ").strip();
            if (text.length() > SNIPPET_MAX) text = text.substring(0, SNIPPET_MAX) + "…";
            sb.append('[').append(label).append("] 来源：").append(h.source())
                    .append("（chunkId=").append(h.chunkId()).append("）\n").append(text).append("\n\n");
        });
        return sb.toString();
    }

    @Tool(name = "get_chunk", description = "按 chunkId 取某一片的完整正文，chunkId 从 search_kb 结果里拿")
    public String getChunk(@ToolParam(description = "片段 id，形如 面试题知识库.pdf#152") String chunkId) {
        if (!allow("get_chunk", chunkId)) return OVER_LIMIT;
        String id = chunkId == null ? "" : chunkId.strip();
        Map<String, Object> c = knowledge.chunk(id);
        if (c == null || !Boolean.TRUE.equals(c.get("found")))
            return "没有 chunkId=" + id + " 的片段，请改用 search_kb 结果里给出的 id。";
        if (!allowed(String.valueOf(c.get("source"))))
            return "chunkId=" + id + " 不在当前检索范围内，请只在范围内的检索结果里取片段。";
        String text = String.valueOf(c.getOrDefault("text", "")).strip();
        if (text.length() > FULL_MAX) text = text.substring(0, FULL_MAX) + "…（已截断）";
        return "来源：" + c.get("source") + "（第 " + c.get("seq") + " 片）\n" + text;
    }

    @Tool(name = "list_documents", description = "列出知识库所有文档及各自片数，用户问资料清单时用")
    public String listDocuments() {
        if (!allow("list_documents", "")) return OVER_LIMIT;
        Map<String, Integer> docs = knowledge.documents();
        if (scope != null) {
            Map<String, Integer> filtered = new LinkedHashMap<>();
            docs.forEach((name, n) -> { if (allowed(name)) filtered.put(name, n); });
            docs = filtered;
        }
        if (docs.isEmpty()) return "知识库当前为空。";
        StringBuilder sb = new StringBuilder("知识库共 " + docs.size() + " 个文档：\n");
        docs.forEach((name, n) -> sb.append("- ").append(name).append("（").append(n).append(" 片）\n"));
        return sb.append("（工具直接返回的清单，回答时照抄即可，不需要标注引用编号）").toString();
    }

    @Tool(name = "doc_stats", description = "返回知识库总量统计（文档数、片段数）")
    public String docStats() {
        if (!allow("doc_stats", "")) return OVER_LIMIT;
        Map<String, Integer> docs = knowledge.documents();
        if (scope == null) {
            return "文档 " + docs.size() + " 个，片段 " + docs.values().stream().mapToInt(Integer::intValue).sum()
                    + " 片。（工具直接返回，不需要标注引用编号）";
        }
        int n = 0, chunks = 0;
        for (Map.Entry<String, Integer> e : docs.entrySet()) {
            if (!allowed(e.getKey())) continue;
            n++;
            chunks += e.getValue() == null ? 0 : e.getValue();
        }
        return "当前范围内文档 " + n + " 个，片段 " + chunks + " 片。（工具直接返回，不需要标注引用编号）";
    }

    private boolean allow(String tool, String input) {
        if (calls.size() >= MAX_CALLS) return false;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tool", tool);
        m.put("input", input);
        calls.add(m);
        return true;
    }

    private int label(HitDto h) {
        Integer old = labelOf.get(h.chunkId());
        if (old != null) return old;
        int n = labelOf.size() + 1;
        labelOf.put(h.chunkId(), n);
        hitOf.put(h.chunkId(), h);
        return n;
    }

    public List<Citation> citations(int max) {
        List<Citation> out = new ArrayList<>();
        for (HitDto h : hitOf.values()) {
            if (out.size() >= max) break;
            out.add(new Citation(h.source(), h.chunkId(), h.text(), h.score() > 0 ? h.score() : h.similarity()));
        }
        return out;
    }

    public int callCount() { return calls.size(); }
    public List<Map<String, Object>> calls() { return calls; }
}
