package com.example.airag.knowledgeService.service.ingest;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 结构化切分：先按"标题 / 问号结尾的编号问题"切，再对过长段落做窗口切分。
 * <p>
 * 为什么不用纯 token 切片：固定 800 token 会把三个问答切进同一片，
 * 检索命中时模型拿到的是 800 字里只有两行相关的噪声（实测在 72 片的面试题库里非常明显）。
 * 片的边界应该跟着文档的语义边界走，这才是"切分策略"真正的含义。
 * <p>
 * 这里的边界规则只认两种：Markdown 标题、以问号结尾的编号问题（1. / 23、）。
 * 不追求通用，够用且可解释；识别不到边界就退回整篇窗口切分。
 */
public final class StructureSplitter {

    /** 行首的 # 标题，或 "12. xxx？" 这种编号问题 */
    private static final Pattern BOUNDARY = Pattern.compile(
            "(?m)^(?:#{1,6}\\s|\\s*\\d{1,3}[.、]\\s?[^\\n]{4,90}[？?]\\s*$)");

    private StructureSplitter() {
    }

    public static List<String> split(String text, int maxChars, int overlap) {
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (normalized.isEmpty()) return List.of();

        List<Integer> starts = new ArrayList<>();
        starts.add(0);
        Matcher m = BOUNDARY.matcher(normalized);
        while (m.find()) {
            if (m.start() > 0 && m.start() != starts.get(starts.size() - 1)) {
                starts.add(m.start());
            }
        }

        List<String> out = new ArrayList<>();
        for (int i = 0; i < starts.size(); i++) {
            int from = starts.get(i);
            int to = i + 1 < starts.size() ? starts.get(i + 1) : normalized.length();
            String seg = normalized.substring(from, to).trim();
            if (seg.isEmpty()) continue;
            out.addAll(window(seg, maxChars, overlap));
        }
        return out;
    }

    /** 段内再按句子切，超长时带 overlap 前移 */
    private static List<String> window(String seg, int maxChars, int overlap) {
        if (seg.length() <= maxChars) return List.of(seg);

        List<String> out = new ArrayList<>();
        int start = 0;
        while (start < seg.length()) {
            int end = Math.min(seg.length(), start + maxChars);
            if (end < seg.length()) {
                // 尽量在句号/问号/换行处断开，避免一句话被腰斩
                int cut = Math.max(seg.lastIndexOf('。', end), Math.max(seg.lastIndexOf('？', end),
                        seg.lastIndexOf('\n', end)));
                if (cut > start + maxChars / 2) end = cut + 1;
            }
            out.add(seg.substring(start, end).trim());
            if (end >= seg.length()) break;
            start = Math.max(start + 1, end - overlap);
        }
        return out;
    }
}
