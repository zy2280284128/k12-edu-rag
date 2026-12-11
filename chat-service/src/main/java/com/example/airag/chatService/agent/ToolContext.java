package com.example.airag.chatService.agent;

import com.example.airag.common.dto.HitDto;
import com.example.airag.chatService.service.RagChatService.Citation;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一次 Agent 请求的共享上下文。
 * <p>
 * 为什么需要它：工具是单例 Spring Bean，多个请求并发时不能把"编号计数器"放在实例字段里。
 * 也不能用 ThreadLocal——工具是在虚拟线程池里跑的，和请求线程不是同一个。
 * 所以由 ReActAgent 每个请求 new 一个，显式传进去。这是最土也最不容易错的隔离方式。
 * <p>
 * 编号为什么必须全局递增：第一版每个 search_kb 都从 [1] 开始，模型答"悬挂见[2]、幂等见[1]"时，
 * 用户看到的引用列表却是按首次出现排的，点开对不上。编号一旦稳定，前端渲染就能一一对应。
 */
public class ToolContext {

    /** 本次请求的检索范围：null = 全库。所有取数工具都必须先问它，否则范围对 Agent 就是摆设 */
    private final Set<String> scope;

    /** chunkId -> 编号，按首次命中顺序编号；重复命中复用旧编号，保证同一片段永远同一个 [n] */
    private final Map<String, Integer> labelOf = new LinkedHashMap<>();
    private final Map<String, HitDto> hitOf = new LinkedHashMap<>();

    public ToolContext() {
        this(null);
    }

    public ToolContext(Set<String> scope) {
        this.scope = scope;
    }

    /** null = 不限；非 null 时只允许这些文档 */
    public Set<String> scope() {
        return scope;
    }

    /** 某文档是否在本次范围内。工具里凡是"直接按名字取数"的地方都要走这里 */
    public boolean allowed(String source) {
        return scope == null || (source != null && scope.contains(source));
    }

    /** 给某个片段分配（或复用）编号 */
    public synchronized int label(HitDto h) {
        Integer old = labelOf.get(h.chunkId());
        if (old != null) return old;
        int n = labelOf.size() + 1;
        labelOf.put(h.chunkId(), n);
        hitOf.put(h.chunkId(), h);
        return n;
    }

    /** 最终引用列表：严格按编号顺序，前 max 条 */
    public synchronized List<Citation> citations(int max) {
        List<Citation> out = new ArrayList<>();
        for (HitDto h : hitOf.values()) {
            if (out.size() >= max) break;
            out.add(new Citation(h.source(), h.chunkId(), h.text(), h.score() > 0 ? h.score() : h.similarity()));
        }
        return out;
    }

    public synchronized int size() {
        return hitOf.size();
    }
}