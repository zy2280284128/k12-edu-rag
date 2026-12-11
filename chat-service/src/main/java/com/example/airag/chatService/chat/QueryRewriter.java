package com.example.airag.chatService.chat;

import com.example.airag.chatService.prompt.PromptRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 查询改写：把"那电池呢？"这类依赖上下文的问题，变成可以独立检索的完整问句。
 * <p>
 * 为什么必须有它：向量检索只认字面语义，"那电池呢"里的"那"和"呢"是纯噪音，
 * query 向量会偏向"泛指"，召回出来的片段和目标差很远。多轮对话里这是第一大故障源。
 * <p>
 * 为什么只在需要时调用：改写要多一次模型调用（约 0.5~1.2s）。
 * 单轮提问、或者问题里根本没有指代时调用它，纯属浪费——用户的第二次追问才需要。
 */
@Component
public class QueryRewriter {

    private static final Logger log = LoggerFactory.getLogger(QueryRewriter.class);

    private static final String PROMPT_REWRITE = "rewrite.zh.v1";

    /** 指代词：出现这些词，才可能省略了主语 */
    private static final Pattern PRONOUN = Pattern.compile(
            "它|他|她|这个|那个|这件|那件|该|其|上面|刚才|前面|这些|那些|这样|那样");

    /** 省略句的尾巴：短句里出现"呢/那/还/也/吗"，基本都在接着上文说 */
    private static final Pattern ELLIPSIS = Pattern.compile("呢|那|还|也|吗|还有");

    private final ChatClient chatClient;
    private final PromptRegistry prompts;

    public QueryRewriter(ChatClient chatClient, PromptRegistry prompts) {
        this.chatClient = chatClient;
        this.prompts = prompts;
    }

    /**
     * @param rewritten 是否真的改写了
     * @param reason    未改写的原因（进 trace，便于统计"改写命中率"）
     */
    public record Result(String question, boolean rewritten, String reason) {
    }

    /** 需要历史；只取最近 3 轮，更早的指代本来也消解不准，还会让 prompt 变长 */
    public Result rewrite(String question, List<ConversationStore.Msg> history) {
        if (history == null || history.isEmpty()) {
            return new Result(question, false, "无历史");
        }
        if (!needsRewrite(question)) {
            return new Result(question, false, "无指代");
        }

        try {
            String historyText = history.stream()
                    .skip(Math.max(0, history.size() - 6L))   // 3 轮 = 6 条
                    .map(m -> ("user".equals(m.role()) ? "用户：" : "助手：") + brief(m.content(), 120))
                    .collect(Collectors.joining("\n"));

            String out = chatClient.prompt()
                    .system(prompts.render(PROMPT_REWRITE, Map.of(
                            "history", historyText,
                            "question", question)))
                    .user(question)
                    .call()
                    .content();

            String cleaned = clean(out);
            // 兜底：模型跑题（写了解释、或者干脆答了题）时宁可不用，也不能把垃圾当 query
            if (cleaned.isBlank() || cleaned.length() > 60 || cleaned.contains("改写")) {
                return new Result(question, false, "模型输出不可用");
            }
            if (cleaned.equals(question)) {
                return new Result(question, false, "改写后相同");
            }
            log.info("rewrite: '{}' -> '{}'", question, cleaned);
            return new Result(cleaned, true, "已改写");
        } catch (Exception e) {
            log.warn("rewrite failed: {}", e.getMessage());
            return new Result(question, false, "改写异常");
        }
    }

    /**
     * 判断是否值得改写。两条路径：
     * 1. 出现指代词（"它""那""该"）→ 一定依赖上文；
     * 2. 很短的省略句（"保修呢""还有吗"）→ 补全才有检索价值。
     * <p>
     * 注意不能"短就改写"：实测「发票」这种两字独立名词会被模型硬凑成"耗材的发票"，
     * 反而污染查询。宁可漏改（召回略差），也不能改错（语义跑偏）。
     */
    private boolean needsRewrite(String q) {
        if (PRONOUN.matcher(q).find()) return true;
        return q.length() <= 6 && ELLIPSIS.matcher(q).find();
    }

    /** 去掉引号、前缀、换行：模型很爱加"改写后："和成对引号 */
    private String clean(String raw) {
        if (raw == null) return "";
        String s = raw.strip().lines().findFirst().orElse("");
        s = s.replaceFirst("^(改写后|改写|结果)[：:]\\s*", "");
        s = s.replaceAll("^[\"'“”「」『』]+|[\"'“”「」『』]+$", "");
        return s.strip();
    }

    private static String brief(String s, int max) {
        if (s == null) return "";
        String one = s.replaceAll("\\s+", " ").strip();
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }
}