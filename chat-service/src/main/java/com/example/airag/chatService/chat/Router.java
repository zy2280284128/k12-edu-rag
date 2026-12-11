package com.example.airag.chatService.chat;

import com.example.airag.chatService.prompt.PromptRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 意图路由：决定"这句话该不该查知识库"。
 * <p>
 * 为什么需要：现在所有输入都走一遍检索。用户说"你好"，系统会去做 embedding、
 * 召回 16 片、筛出 1 片、再让模型说"资料中未找到"——耗时 3s，体验荒谬。
 * <p>
 * 为什么是"规则优先 + LLM 兜底"，而不是全交给 LLM：
 * 全 LLM 判断每次多 600~1200ms，而 95% 的输入其实用两条正则就能分清。
 * 把 LLM 留给真正模糊的句子（短、没有疑问特征、也不像寒暄），
 * 这是"先用便宜手段，贵的用在刀刃上"的典型取舍。
 */
@Component
public class Router {

    private static final Logger log = LoggerFactory.getLogger(Router.class);

    private static final String PROMPT_ROUTER = "router.zh.v1";

    /** 寒暄/元问题：命中就直接回，不检索、也不调模型 */
    private static final Pattern CHITCHAT = Pattern.compile(
            "^(你好|您好|hi|hello|嗨|哈喽|在吗|在不在|谢谢|多谢|感谢|thanks|再见|拜拜|"
                    + "你是谁|你叫什么|你能做什么|你会什么|怎么用你|你是谁开发的)[\\s,，。.!！?？~～]*$",
            Pattern.CASE_INSENSITIVE);

    /** 疑问特征：命中就认定是需要查资料的知识问题，直接走检索，省掉一次模型调用 */
    private static final List<String> FACTUAL_HINTS = List.of(
            "？", "?", "吗", "呢", "怎么", "如何", "为什么", "为何", "什么", "多少", "多久", "多长", "多大",
            "哪", "是否", "能不能", "可不可以", "可以吗", "有没有", "是不是", "会不会", "区别", "流程", "步骤",
            "支持", "要求", "配置", "参数", "型号", "保修", "价格", "费用");

    private final ChatClient chatClient;
    private final PromptRegistry prompts;

    public Router(ChatClient chatClient, PromptRegistry prompts) {
        this.chatClient = chatClient;
        this.prompts = prompts;
    }

    /**
     * @param source 命中来源：rule / llm / fallback，进 trace 用。
     *               面试里"多少比例是规则命中"这个数字比"我做了路由"有说服力。
     */
    public record Route(String intent, boolean needRetrieval, String reason, String source) {
    }

    /**
     * 结构化输出的目标类型。
     * 用 public 字段 + 无参构造，而不是 record：Spring AI 的 JSON 转换用的 ObjectMapper
     * 不一定注册了 ParameterNamesModule，record 反序列化可能因拿不到参数名而失败。
     */
    public static class RouteResult {
        public String intent;
        public boolean needRetrieval;
        public String reason;
    }

    public Route route(String question) {
        return route(question, false);
    }

    /**
     * @param scoped 范围已收敛（客服页一定带 categoryId）：这种请求里句句都是业务问题，
     *               没必要再花一次模型调用去判断"要不要查资料"——本地 7B 上一次要 70 秒。
     */
    public Route route(String question, boolean scoped) {
        String q = question.strip();

        if (CHITCHAT.matcher(q).matches()) {
            return new Route("chat", false, "寒暄/元问题", "rule");
        }
        if (scoped) {
            return new Route("kb", true, "范围已收敛", "rule");
        }
        if (looksFactual(q)) {
            return new Route("kb", true, "含疑问特征", "rule");
        }
        return llmRoute(q);
    }

    private boolean looksFactual(String q) {
        if (q.length() >= 12) return true;   // 长句几乎都是真问题，别浪费一次模型调用
        return FACTUAL_HINTS.stream().anyMatch(q::contains);
    }

    private Route llmRoute(String q) {
        try {
            RouteResult r = chatClient.prompt()
                    .system(prompts.render(PROMPT_ROUTER, Map.of()))
                    .user(q)
                    .call()
                    .entity(RouteResult.class);

            if (r == null || r.intent == null) return fallback(q, "模型返回空");
            String intent = r.intent.strip().toLowerCase();
            if (!intent.equals("kb") && !intent.equals("chat") && !intent.equals("meta")) {
                return fallback(q, "非法 intent=" + intent);
            }
            boolean need = !intent.equals("chat");
            log.debug("route llm q='{}' -> {} ({})", q, intent, r.reason);
            return new Route(intent, need, r.reason == null ? "" : r.reason, "llm");
        } catch (Exception e) {
            return fallback(q, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * 兜底一律按"需要检索"处理：
     * 分类失败最坏的结果是多花一次检索，而误判成闲聊会让用户的问题根本得不到回答。
     * 出错方向的取舍，要选"体验损失小"的那边。
     */
    private Route fallback(String q, String why) {
        log.warn("router fallback for '{}': {}", q, why);
        return new Route("kb", true, "分类失败，按知识问答处理", "fallback");
    }
}