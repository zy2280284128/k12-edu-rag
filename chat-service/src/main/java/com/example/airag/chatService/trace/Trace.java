package com.example.airag.chatService.trace;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次提问的流水线埋点。
 * <p>
 * 为什么要做：Agent 阶段一次请求会有 3~5 次模型调用 + 若干次工具调用，
 * 没有逐步耗时就是盲飞；面试时能掏出"第 2 步召回为空，所以第 3 步换了关键词"，
 * 比任何形容词都有说服力。
 * <p>
 * 设计取舍：steps 里存的是"相对上一步的耗时"，不是绝对时间戳——
 * 读日志时 120ms/380ms/2100ms 一眼能看出瓶颈，时间戳还得自己减。
 */
public class Trace {

    /** 单条记录最长保留多少字符（输入输出都可能很长，日志不能爆炸） */
    private static final int BRIEF_MAX = 200;

    private final String id;
    private final String conversationId;
    private final String question;
    private final long startedAt = System.currentTimeMillis();
    private long lastStepAt = startedAt;
    private final List<Map<String, Object>> steps = new ArrayList<>();

    public Trace(String id, String conversationId, String question) {
        this.id = id;
        this.conversationId = conversationId;
        this.question = question;
    }

    /**
     * 记一步。
     *
     * @param name 步骤名：retrieve / rerank / assemble / llm / tool:search_kb
     * @param in   输入摘要（可空）
     * @param out  输出摘要（可空）
     */
    public Trace step(String name, Object in, Object out) {
        long now = System.currentTimeMillis();
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("name", name);
        s.put("ms", now - lastStepAt);
        s.put("in", brief(in));
        s.put("out", brief(out));
        steps.add(s);
        lastStepAt = now;
        return this;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("cid", conversationId);
        m.put("q", brief(question));
        m.put("totalMs", System.currentTimeMillis() - startedAt);
        m.put("steps", steps);
        return m;
    }

    private static String brief(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).replaceAll("\\s+", " ").trim();
        return s.length() <= BRIEF_MAX ? s : s.substring(0, BRIEF_MAX) + "…";
    }

    public String getId() {
        return id;
    }

    public List<Map<String, Object>> steps() {
        return steps;
    }
}