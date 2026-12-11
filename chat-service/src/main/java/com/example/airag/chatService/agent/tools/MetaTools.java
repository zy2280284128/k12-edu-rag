package com.example.airag.chatService.agent.tools;

import com.example.airag.chatService.agent.AgentTool;
import com.example.airag.chatService.agent.ToolContext;
import com.example.airag.chatService.client.KnowledgeClient;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 文档清单 + 统计：经 RPC 取数，让 Agent 能答"知识库里有什么"。 */
public class MetaTools {

    @Component
    public static class ListDocumentsTool implements AgentTool {
        private final KnowledgeClient knowledge;

        public ListDocumentsTool(KnowledgeClient knowledge) {
            this.knowledge = knowledge;
        }

        @Override public String name() { return "list_documents"; }
        @Override public String description() {
            return "列出知识库里所有文档及各自片数。用户问\"有哪些资料/收录了什么\"时用它，不要用 search_kb";
        }
        @Override public String inputExample() { return "{}"; }

        @Override
        public String execute(Map<String, Object> input, ToolContext ctx) {
            Map<String, Integer> docs = knowledge.documents();
            docs = docs.entrySet().stream()
                    .filter(e -> ctx.allowed(e.getKey()))
                    .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue,
                            (a, b) -> a, java.util.LinkedHashMap::new));
            if (docs.isEmpty()) {
                return ctx.scope() == null ? "知识库当前为空。"
                        : "当前检索范围内没有可列的文档（范围=" + String.join("、", ctx.scope()) + "）。";
            }
            StringBuilder sb = new StringBuilder("知识库共 " + docs.size() + " 个文档：\n");
            docs.forEach((name, n) -> sb.append("- ").append(name).append("（").append(n).append(" 片）\n"));
            return sb.append("（这是工具直接返回的清单，回答时照抄即可，不需要标注引用编号）").toString();
        }
    }

    @Component
    public static class DocStatsTool implements AgentTool {
        private final KnowledgeClient knowledge;

        public DocStatsTool(KnowledgeClient knowledge) {
            this.knowledge = knowledge;
        }

        @Override public String name() { return "doc_stats"; }
        @Override public String description() { return "返回知识库总量统计（文档数、片段数）"; }
        @Override public String inputExample() { return "{}"; }

        @Override
        public String execute(Map<String, Object> input, ToolContext ctx) {
            Map<String, Integer> docs = knowledge.documents();
            if (ctx.scope() == null) {
                return "文档 " + docs.size() + " 个，片段 " + docs.values().stream().mapToInt(Integer::intValue).sum()
                        + " 片。（工具直接返回，不需要标注引用编号）";
            }
            int n = 0, chunks = 0;
            for (Map.Entry<String, Integer> e : docs.entrySet()) {
                if (!ctx.allowed(e.getKey())) continue;
                n++;
                chunks += e.getValue() == null ? 0 : e.getValue();
            }
            return "当前范围内文档 " + n + " 个，片段 " + chunks + " 片。（工具直接返回，不需要标注引用编号）";
        }
    }
}
