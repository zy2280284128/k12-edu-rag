package com.example.airag.chatService.agent.tools;

import com.example.airag.chatService.agent.AgentTool;
import com.example.airag.chatService.agent.ToolContext;
import com.example.airag.chatService.client.KnowledgeClient;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 取全文工具：按 chunkId 经 RPC 取完整正文。 */
@Component
public class GetChunkTool implements AgentTool {

    private static final int FULL_MAX = 1200;
    private final KnowledgeClient knowledge;

    public GetChunkTool(KnowledgeClient knowledge) {
        this.knowledge = knowledge;
    }

    @Override public String name() { return "get_chunk"; }
    @Override public String description() {
        return "按 chunkId 取某一片的完整正文。chunkId 从 search_kb 的结果里拿，不要自己编";
    }
    @Override public String inputExample() { return "{\"chunkId\":\"面试题知识库.pdf#152\"}"; }

    @Override
    public String execute(Map<String, Object> input, ToolContext ctx) {
        String id = input.get("chunkId") == null ? "" : String.valueOf(input.get("chunkId")).strip();
        if (id.isBlank()) return "取全文失败：chunkId 不能为空";
        Map<String, Object> c = knowledge.chunk(id);
        if (c == null || !Boolean.TRUE.equals(c.get("found"))) {
            return "没有 chunkId=" + id + " 的片段。请改用 search_kb 结果里给出的 id。";
        }
        String text = String.valueOf(c.getOrDefault("text", "")).strip();
        if (text.length() > FULL_MAX) text = text.substring(0, FULL_MAX) + "…（已截断）";
        return "来源：" + c.get("source") + "（第 " + c.get("seq") + " 片）\n" + text;
    }
}
