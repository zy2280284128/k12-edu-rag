package com.example.airag.chatService.retrieval;

import com.example.airag.common.dto.HitDto;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 上下文装配：把召回的片段整理成"适合喂给模型"的样子。
 * <p>
 * 这一步不改模型、不加延迟，是整条链路里性价比最高的优化。它解决三个具体问题：
 * <p>
 * 1. **断裂**：chunk 是按 800 字切的，一个答案常跨两片。只召回其中一片，读起来像断句。
 * 同一文档、序号相邻的两片如果在结果里同时出现，就拼回去。
 * 2. **重复**：chunk 之间有 350 字重叠，top5 里经常有两片内容重合一半，白占预算。
 * 3. **超预算**：5 片 × 800 字 = 4000 字，接近模型窗口的一半，回答反而没空间。
 * 按分数从高到低填，填到预算为止。
 */
@Component
public class ContextAssembler {

    /**
     * 上下文预算（字符数）。中文约 1 字 ≈ 1 token，留足窗口给回答。
     * <p>
     * 做成可配置的原因：内网 CPU 跑的模型 prefill 很慢（7B 在 i5 上约 30 tok/s），
     * 预算从 3000 降到 1800 能省掉近一半等待；官方 API 则没必要省这点。
     * 值写在 chat-service 的 application.yml（app.rag.context-budget-chars）。
     */
    private final int budgetChars;

    /**
     * 单片的字符上限。预算 600 时，一片 800 字的原文会吃掉全部预算，
     * 剩下的片全被丢掉、或者被截成半句话——两种都很糟。
     * 按片切一刀（默认 300），保证"两片各取最相关的一段"而不是"一片全文 + 零片"。
     */
    private final int chunkChars;

    /** 找重叠时最多比对的长度：chunk overlap 是 350，留点余量 */
    private static final int MAX_OVERLAP_SCAN = 400;

    /** 文本相似度超过这个值就认为是重复片段 */
    private static final double DUP_THRESHOLD = 0.85;

    public ContextAssembler(@org.springframework.beans.factory.annotation.Value("${app.rag.context-budget-chars:3000}")
                            int budgetChars,
                            @org.springframework.beans.factory.annotation.Value("${app.rag.chunk-budget-chars:0}")
                            int chunkChars) {
        this.budgetChars = budgetChars;
        this.chunkChars = chunkChars;
    }

    /**
     * @param beforeChars 装配前总字符数
     * @param afterChars  装配后总字符数（用于衡量"省了多少 token"）
     */
    public record Result(List<HitDto> hits, int beforeChars, int afterChars) {
        public int saved() {
            return beforeChars - afterChars;
        }
    }

    public Result pack(List<HitDto> hits) {
        if (hits == null || hits.isEmpty()) {
            return new Result(List.of(), 0, 0);
        }
        int before = totalChars(hits);

        List<HitDto> merged = mergeAdjacent(hits);
        List<HitDto> unique = dedupe(merged);
        List<HitDto> budgeted = applyBudget(unique);

        return new Result(budgeted, before, totalChars(budgeted));
    }

    /** 同文档、序号相邻 → 拼成一段，并去掉重叠部分 */
    private List<HitDto> mergeAdjacent(List<HitDto> hits) {
        List<Slot> slots = new ArrayList<>();
        for (HitDto h : hits) {
            Slot target = null;
            for (Slot s : slots) {
                // 允许链式拼接（0+1+2）：只靠 endSeq 判断相邻即可。
                // 原实现在合并一次后置 merged=true 挡住后续合并，三片连续命中时会留下两个块，
                // 而 800/350 的切分下一段答案跨三片很常见。
                if (s.hit.source().equals(h.source()) && s.endSeq + 1 == h.seq()) {
                    target = s;
                    break;
                }
            }
            if (target == null) {
                slots.add(new Slot(h));
            } else {
                String joined = joinWithOverlap(target.hit.text(), h.text());
                target.hit = new HitDto(target.hit.chunkId(), target.hit.source(), target.hit.seq(),
                        joined, target.hit.similarity(), target.hit.score());
                target.endSeq = h.seq();
            }
        }
        return slots.stream().map(s -> s.hit).toList();
    }

    /**
     * 拼接两段文本并去掉重叠：找 a 的最长后缀等于 b 的前缀。
     * 直接 a + b 会把 350 字的重叠部分重复一遍，模型读到会以为是两处不同的说法。
     */
    static String joinWithOverlap(String a, String b) {
        if (a == null || a.isEmpty()) return b == null ? "" : b;
        if (b == null || b.isEmpty()) return a;
        int limit = Math.min(MAX_OVERLAP_SCAN, Math.min(a.length(), b.length()));
        for (int len = limit; len >= 20; len--) {   // 太短的重叠（<20 字）多半是巧合，忽略
            if (a.regionMatches(a.length() - len, b, 0, len)) {
                return a + b.substring(len);
            }
        }
        return a + "\n" + b;
    }

    /** 去重：保留分数高的那一片；用字符二元组 Jaccard 判断，纯 CPU，几毫秒 */
    private List<HitDto> dedupe(List<HitDto> hits) {
        List<HitDto> out = new ArrayList<>();
        for (HitDto h : hits) {
            boolean dup = false;
            for (HitDto kept : out) {
                if (similar(kept.text(), h.text()) >= DUP_THRESHOLD) {
                    dup = true;
                    break;
                }
            }
            if (!dup) out.add(h);
        }
        return out;
    }

    /** 按预算裁剪：分数高的优先，最后一片可以截断（截断到 120 字以下就没意义，直接丢） */
    private List<HitDto> applyBudget(List<HitDto> hits) {
        List<HitDto> out = new ArrayList<>();
        int used = 0;
        for (HitDto h : hits) {
            // 先按单片上限切：切片从段落开头开始，"答案在前 300 字里"的比例远高于随机位置
            String text = h.text();
            if (chunkChars > 0 && text.length() > chunkChars) {
                text = text.substring(0, chunkChars - 1) + "…";
            }
            int len = text.length();
            int remaining = budgetChars - used;
            if (len <= remaining) {
                out.add(new HitDto(h.chunkId(), h.source(), h.seq(), text, h.similarity(), h.score()));
                used += len;
                continue;
            }
            if (remaining > 120) {
                String cut = text.substring(0, remaining - 1) + "…";
                out.add(new HitDto(h.chunkId(), h.source(), h.seq(), cut, h.similarity(), h.score()));
                used += cut.length();
            }
            break;
        }
        return out;
    }

    private static int totalChars(List<HitDto> hits) {
        return hits.stream().mapToInt(h -> h.text().length()).sum();
    }

    /** 字符二元组 Jaccard：比逐字比对更能容忍标点差异，又比编辑距离便宜 */
    static double similar(String a, String b) {
        if (a == null || b == null) return 0;
        if (a.equals(b)) return 1;
        Set<String> sa = bigrams(a);
        Set<String> sb = bigrams(b);
        if (sa.isEmpty() || sb.isEmpty()) return 0;
        Set<String> inter = new HashSet<>(sa);
        inter.retainAll(sb);
        Set<String> union = new HashSet<>(sa);
        union.addAll(sb);
        return (double) inter.size() / union.size();
    }

    private static Set<String> bigrams(String s) {
        String t = s.replaceAll("\\s+", "");
        Set<String> set = new HashSet<>(Math.max(16, t.length()));
        for (int i = 0; i + 1 < t.length(); i++) {
            set.add(t.substring(i, i + 2));
        }
        return set;
    }

    /** 可变的合并槽位：seq 会随着合并往后延伸 */
    private static final class Slot {
        HitDto hit;
        int endSeq;

        Slot(HitDto hit) {
            this.hit = hit;
            this.endSeq = hit.seq();
        }
    }
}