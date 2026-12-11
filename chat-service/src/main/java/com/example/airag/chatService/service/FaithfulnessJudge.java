package com.example.airag.chatService.service;

import com.example.airag.chatService.prompt.PromptRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;

/**
 * 忠实度校验（Faithfulness）：回答里的每句话，是否真的被引用的片段支撑。
 * <p>
 * 为什么正确率不够用：正确率只能测"答对没"，测不了"是不是编的"。
 * 一段读起来很像样、但资料里压根没写的回答，在正确率上是看不出来的——
 * 这恰恰是 RAG 最致命的问题（幻觉），也是面试里必问的一项。
 * <p>
 * 为什么做成"按需触发"而不是每次都算：多一次模型调用约 600ms。
 * 放进主链路会让每次提问都变慢，而用户大多不关心分数。所以放在答案出来之后，
 * 由用户点"查可信度"再算。
 */
@Service
public class FaithfulnessJudge {

    private static final Logger log = LoggerFactory.getLogger(FaithfulnessJudge.class);

    private static final String PROMPT_JUDGE = "judge.zh.v1";

    /** 参考资料截断上限：太长会让判分变慢，且超出部分对判断帮助很小 */
    private static final int CONTEXT_MAX = 2500;

    private final ChatClient chatClient;
    private final PromptRegistry prompts;

    public FaithfulnessJudge(ChatClient chatClient, PromptRegistry prompts) {
        this.chatClient = chatClient;
        this.prompts = prompts;
    }

    /** 用 public 字段 + 无参构造，理由同 Router：record 反序列化可能因缺参数名模块而失败 */
    public static class JudgeResult {
        public double faithful;
        public List<String> unsupported;
        public String comment;
    }

    public record Snippet(String source, String text) {
    }

    /** 任何异常都降级成"未判定"，绝不影响正常问答 */
    public JudgeResult judge(String answer, List<Snippet> snippets) {
        JudgeResult fallback = new JudgeResult();
        fallback.faithful = -1;
        fallback.unsupported = List.of();
        fallback.comment = "未能判定";

        if (answer == null || answer.isBlank()) return fallback;
        if (snippets == null || snippets.isEmpty()) return fallback;

        try {
            StringBuilder ctx = new StringBuilder();
            for (int i = 0; i < snippets.size(); i++) {
                ctx.append('[').append(i + 1).append("] 来源：").append(snippets.get(i).source()).append('\n')
                        .append(snippets.get(i).text()).append("\n\n");
                if (ctx.length() > CONTEXT_MAX) break;
            }

            JudgeResult r = chatClient.prompt()
                    .system(prompts.render(PROMPT_JUDGE, Map.of(
                            "context", ctx.toString(),
                            "answer", answer)))
                    .user("请判断上面这段回答的忠实度。")
                    .call()
                    .entity(JudgeResult.class);

            if (r == null) return fallback;
            // 模型偶尔会给 1.5 或者 -0.2，夹到合法区间，避免前端画出奇怪的进度条
            r.faithful = Math.max(0, Math.min(1, r.faithful));
            if (r.unsupported == null) r.unsupported = List.of();
            if (r.unsupported.size() > 3) r.unsupported = r.unsupported.subList(0, 3);
            return r;
        } catch (Exception e) {
            log.warn("faithfulness judge failed: {}", e.getMessage());
            return fallback;
        }
    }
}