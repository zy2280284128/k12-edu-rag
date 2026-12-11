package com.example.airag.chatService.agent.tools;

import com.example.airag.chatService.agent.AgentTool;
import com.example.airag.chatService.agent.ToolContext;
import com.example.airag.chatService.client.KnowledgeClient;
import com.example.airag.chatService.service.RuntimeFlags;
import com.example.airag.common.dto.HitDto;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** 检索工具：经 KnowledgeClient RPC 取数，编号由 ToolContext 统一分配。 */
@Component
public class SearchKbTool implements AgentTool {

    private static final int CANDIDATE_K = 12;
    private static final int SHOW_K = 4;
    private static final int SNIPPET_MAX = 500;

    private final KnowledgeClient knowledge;
    private final RuntimeFlags flags;

    public SearchKbTool(KnowledgeClient knowledge, RuntimeFlags flags) {
        this.knowledge = knowledge;
        this.flags = flags;
    }

    @Override public String name() { return "search_kb"; }

    @Override public String description() {
        return "按语义检索内部知识库，适合查具体事实、参数、流程、方案对比。不适合寒暄，也不适合查知识库里有哪些文档（那用 list_documents）";
    }

    @Override public String inputExample() { return "{\"query\":\"开考限流方案\",\"topK\":4}"; }

    @Override
    public String execute(Map<String, Object> input, ToolContext ctx) {
        String query = str(input.get("query"));
        if (query.isBlank()) return "检索失败：query 不能为空";
        int topK = Math.min(SHOW_K, Math.max(1, num(input.get("topK"), SHOW_K)));

        List<HitDto> hits = knowledge.retrieveHits(query, Math.max(CANDIDATE_K, topK), ctx.scope(), flags.hybrid(), false);
        if (hits.isEmpty()) {
            return "检索 \"" + query + "\" 没有命中任何片段。"
                    + (ctx.scope() == null ? "可以换一个更具体的关键词再试。" : "当前只检索限定范围内的文档，可以换词或放开范围。");
        }

        List<HitDto> top = hits.stream().limit(topK).toList();
        StringBuilder sb = new StringBuilder("检索 \"" + query + "\" 命中 " + hits.size() + " 片，最相关的 " + top.size() + " 片：\n\n");
        for (HitDto h : top) {
            int label = ctx.label(h);
            String text = h.text().replaceAll("\\s+", " ").strip();
            if (text.length() > SNIPPET_MAX) text = text.substring(0, SNIPPET_MAX) + "…";
            sb.append('[').append(label).append("] 来源：").append(h.source())
                    .append("（chunkId=").append(h.chunkId()).append("）\n").append(text).append("\n\n");
        }
        return sb.toString();
    }

    private static String str(Object o) { return o == null ? "" : String.valueOf(o).strip(); }
    private static int num(Object o, int dft) {
        try { return Integer.parseInt(String.valueOf(o).trim()); } catch (Exception e) { return dft; }
    }
}
