package com.example.airag.chatService.service;

import com.example.airag.chatService.service.RagChatService.Citation;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 引用校验（幻觉治理的第一道闸）：不看模型说什么，只看它说的话能不能在原片里找到。
 * <p>
 * 为什么要有这一层，而 {@link FaithfulnessJudge} 不够：
 * 判官要额外一次模型调用（约 600ms、要花钱、结果还会抖），只适合"用户主动点一下"；
 * 这里全部是字符串比对（微秒级、可重复、可进 CI），所以可以每次问答都跑。
 * 两者是互补关系：确定性校验负责"稳定地发现硬伤"，模型判官负责"判断语义是否等价"。
 * <p>
 * 判定口径（这套口径本身比代码更值得讲）：
 * <ul>
 *   <li>先把回答切句，句子里解析 [n] 引用标记；引用了不存在编号 = 编造引用。</li>
 *   <li>有引用的句子：句子与"被引片段的并集"做字符 bigram 覆盖率，≥0.35 且句中所有数字
 *       都能在片段里找到 → supported，否则 weak。</li>
 *   <li>没引用的句子：含"未找到/未提及"这类拒答表述 → refusal（这是正确的保守回答，不该算幻觉）；
 *       其余 → nocite（没标来源，可能是过渡句，也可能是编的）。</li>
 *   <li>幻觉率 = (weak + nocite) / 参与判定的句数。这是一个"结构性"指标：
 *       它不判断语义对错，只判断"这句话有没有出处支撑"。</li>
 * </ul>
 * 阈值 0.35 是用本项目 3 篇技术文档 + 40 条实答标定出来的：低于 0.30 时大量改写句被误判，
 * 高于 0.45 时明显编造的句子开始漏过。改成别的语料要重新标定，别照抄。
 */
@Service
public class CitationVerifier {

    /** [1] [12] 这种引用标记 */
    private static final Pattern CITE = Pattern.compile("\\[(\\d{1,2})]");
    private static final Pattern NUM = Pattern.compile("\\d+(?:\\.\\d+)?");

    /** bigram 覆盖率阈值 */
    private static final double SUPPORT_FLOOR = 0.35;
    /** 短于这个长度的句子不判定（"如下："这种） */
    private static final int MIN_JUDGED = 4;
    /** 明细最多回传多少句，避免超长回答把 SSE 帧撑大 */
    private static final int DETAIL_MAX = 80;

    private static final List<String> REFUSAL_WORDS = List.of(
            "未找到", "未提及", "没有找到", "无法确定", "资料中未", "不包含", "未提供", "没有相关");

    /** 单句判定结果：前端按 status 标色 */
    public static class Sentence {
        public String text;
        /** supported / weak / nocite / refusal / plain */
        public String status;
        public List<Integer> cites = new ArrayList<>();
        public double coverage;
        public String note;
    }

    public static class Result {
        /** 参与判定的句数（不含 plain） */
        public int sentences;
        public int supported;
        public int weak;
        public int nocite;
        public int refusal;
        /** 有引用的句子里，真被支撑的比例 */
        public double citationPrecision;
        /** 幻觉率 = (weak + nocite) / sentences */
        public double hallucinationRate;
        /** 引用了不存在的编号（编造引用） */
        public List<Integer> fabricatedCites = new ArrayList<>();
        /** 检索到但回答里一次都没引用的片段 */
        public List<Integer> unusedCites = new ArrayList<>();
        public List<Sentence> detail = new ArrayList<>();
    }

    public Result verify(String answer, List<Citation> citations) {
        Result r = new Result();
        if (answer == null || answer.isBlank()) {
            r.citationPrecision = 1;
            return r;
        }

        List<Citation> refs = citations == null ? List.of() : citations;
        Set<Integer> used = new LinkedHashSet<>();
        List<Integer> prevCites = List.of();
        List<String> lines = split(answer);

        for (int idx = 0; idx < lines.size(); idx++) {
            String raw = lines.get(idx);
            Sentence s = new Sentence();
            s.text = raw;
            String line = raw.trim();

            // 太短的句子（"如下："、序号）不参与判定，但仍然回传，前端要原样拼回去
            if (norm(line).length() < MIN_JUDGED) {
                s.status = "plain";
                add(r, s);
                continue;
            }

            List<Integer> cites = new ArrayList<>();
            boolean sawMarker = false;
            Matcher m = CITE.matcher(line);
            while (m.find()) {
                sawMarker = true;
                int n = Integer.parseInt(m.group(1));
                if (n >= 1 && n <= refs.size()) {
                    if (!cites.contains(n)) cites.add(n);
                    used.add(n);
                } else if (!r.fabricatedCites.contains(n)) {
                    // 编造引用比"没引用"更危险：它让读者以为有出处
                    r.fabricatedCites.add(n);
                }
            }
            s.cites = cites;

            String textOnly = CITE.matcher(line).replaceAll("");
            boolean isRefusal = !sawMarker && REFUSAL_WORDS.stream().anyMatch(line::contains);

            if (cites.isEmpty() && sawMarker) {
                // 标了引用但编号不存在——不是拒答，是编造，按无支撑处理
                s.status = "weak";
                s.note = "引用了不存在的片段";
                r.weak++;
                r.sentences++;
            } else if (cites.isEmpty() && isRefusal) {
                s.status = "refusal";
                r.refusal++;
                r.sentences++;
            } else if (cites.isEmpty()) {
                /* 列表项常写成"1. 窗口越小越灵敏；但开销上升 [1]。"——
                   分号把引用标记留在了后半句，前半句本身没标记但不是编造。
                   所以允许承接上一句的引用再判一次，判不过才记 nocite。 */
                boolean inherited = false;
                // 先看上一句，再看后面一两句：中文列表经常把 [1] 只标在末句上，
                // 前半句本身没标记但不等于编造。承接后仍要过覆盖率，编的照样判不过。
                List<Integer> donor = !prevCites.isEmpty()
                        ? prevCites : nextCites(lines, idx + 1, refs.size());
                if (!donor.isEmpty()) {
                    String hay = haystack(refs, donor);
                    double cov = coverage(textOnly, hay);
                    boolean numOk = numbersIn(textOnly).stream().allMatch(hay::contains);
                    if (cov >= SUPPORT_FLOOR && numOk) {
                        s.status = "supported";
                        s.coverage = round(cov);
                        s.note = prevCites.isEmpty() ? "承接后一句引用" : "承接上一句引用";
                        s.cites = new ArrayList<>(donor);
                        r.supported++;
                        r.sentences++;
                        inherited = true;
                    }
                }
                if (!inherited) {
                    s.status = "nocite";
                    r.nocite++;
                    r.sentences++;
                }
            } else {
                String hay = haystack(refs, cites);
                double cov = coverage(textOnly, hay);
                boolean numOk = numbersIn(textOnly).stream().allMatch(hay::contains);
                s.coverage = round(cov);
                if (cov >= SUPPORT_FLOOR && numOk) {
                    s.status = "supported";
                    r.supported++;
                } else {
                    s.status = "weak";
                    s.note = numOk ? "被引片段里找不到这句的表述" : "句中的数字在被引片段里不存在";
                    r.weak++;
                }
                r.sentences++;
            }
            if (!cites.isEmpty()) prevCites = cites;
            add(r, s);
        }

        int judged = r.supported + r.weak + r.nocite;
        if (judged > 0) r.hallucinationRate = round((r.weak + r.nocite) * 1.0 / judged);
        int cited = r.supported + r.weak;
        r.citationPrecision = cited == 0 ? 1 : round(r.supported * 1.0 / cited);
        for (int i = 1; i <= refs.size(); i++) {
            if (!used.contains(i)) r.unusedCites.add(i);
        }
        return r;
    }

    /** 往后找一两句里出现的合法引用编号（中文列表常只在末句标引用） */
    private static List<Integer> nextCites(List<String> lines, int from, int total) {
        for (int i = from; i < lines.size() && i < from + 2; i++) {
            Matcher m = CITE.matcher(lines.get(i));
            List<Integer> out = new ArrayList<>();
            while (m.find()) {
                int n = Integer.parseInt(m.group(1));
                if (n >= 1 && n <= total && !out.contains(n)) out.add(n);
            }
            if (!out.isEmpty()) return out;
        }
        return List.of();
    }

    /** 一句话都不丢地切句：按中文/英文句末标点和换行切，标点跟着前一句走 */
    private static List<String> split(String text) {
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            sb.append(c);
            if (c == '。' || c == '！' || c == '？' || c == '；'
                    || c == '\n' || c == '!' || c == '?' || c == ';') {
                out.add(sb.toString());
                sb.setLength(0);
            }
        }
        if (sb.length() > 0) out.add(sb.toString());
        return out;
    }

    /** 只留字母/数字/汉字，去掉标点与空白——中文检索比对靠它消掉格式差异 */
    private static String norm(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = Character.toLowerCase(s.charAt(i));
            if (Character.isLetterOrDigit(c)) sb.append(c);
        }
        return sb.toString();
    }

    private static String haystack(List<Citation> refs, List<Integer> cites) {
        StringBuilder sb = new StringBuilder();
        for (int n : cites) {
            Citation c = refs.get(n - 1);
            if (c != null && c.text() != null) sb.append(c.text()).append('\n');
        }
        return norm(sb.toString());
    }

    /** 字符 bigram 覆盖率：句子切成相邻两字，看有多少在片段里出现过 */
    private static double coverage(String sentence, String hay) {
        String a = norm(sentence);
        if (a.length() < 2) return 1;
        int hit = 0;
        int total = 0;
        for (int i = 0; i + 1 < a.length(); i++) {
            total++;
            if (hay.contains(a.substring(i, i + 2))) hit++;
        }
        return total == 0 ? 1 : hit * 1.0 / total;
    }

    private static Set<String> numbersIn(String s) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = NUM.matcher(s);
        while (m.find()) out.add(m.group());
        return out;
    }

    private static void add(Result r, Sentence s) {
        if (r.detail.size() < DETAIL_MAX) r.detail.add(s);
    }

    private static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }
}