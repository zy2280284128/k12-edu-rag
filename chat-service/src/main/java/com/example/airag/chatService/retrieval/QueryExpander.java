package com.example.airag.chatService.retrieval;

import com.example.airag.chatService.prompt.PromptRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 多查询扩展（MQE）：把召回失败的问题换几种说法再查一遍。
 * <p>
 * 为什么需要：单个词或口语化的问题（"耗材"、"那个坏了咋办"）与原文字面差距大，
 * 向量相似度经常跌破阈值直接召回为空。换说法能把"用户怎么说"和"文档怎么写"对上。
 * <p>
 * 为什么是"触发式"而不是每次都做：扩一次要多 1 次模型调用 + 3 次检索，
 * 而无条件启用会让每次提问都慢 1 秒以上。只有确实召回不动时才值得花这个钱。
 */
@Component
public class QueryExpander {

    private static final Logger log = LoggerFactory.getLogger(QueryExpander.class);

    private static final String PROMPT_EXPAND = "expand.zh.v1";

    /** 最多生成 3 个变体：再多收益递减，成本线性涨 */
    private static final int MAX_VARIANTS = 3;

    private final ChatClient chatClient;
    private final PromptRegistry prompts;

    public QueryExpander(ChatClient chatClient, PromptRegistry prompts) {
        this.chatClient = chatClient;
        this.prompts = prompts;
    }

    /** 返回除原问题外的替代表述；失败返回空列表（调用方按"没扩展"处理，不阻断主链路） */
    public List<String> expand(String question) {
        try {
            String[] arr = chatClient.prompt()
                    .system(prompts.render(PROMPT_EXPAND, Map.of("question", question)))
                    .user(question)
                    .call()
                    .entity(String[].class);

            if (arr == null) return List.of();

            // 去重 + 去掉和原问题一样的 + 限长，避免把噪音又检索一遍
            LinkedHashSet<String> set = new LinkedHashSet<>();
            Arrays.stream(arr)
                    .filter(s -> s != null && !s.isBlank())
                    .map(String::strip)
                    .filter(s -> !s.equals(question))
                    .filter(s -> s.length() <= 40)
                    .forEach(set::add);

            List<String> out = new ArrayList<>(set).subList(0, Math.min(MAX_VARIANTS, set.size()));
            log.info("expand '{}' -> {}", question, out);
            return out;
        } catch (Exception e) {
            log.warn("expand failed: {}", e.getMessage());
            return List.of();
        }
    }
}