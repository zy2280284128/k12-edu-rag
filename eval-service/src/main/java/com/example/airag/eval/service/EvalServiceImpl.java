package com.example.airag.eval.service;

import com.example.airag.common.dto.AgentSolveResponse;
import com.example.airag.common.dto.AskResponse;
import com.example.airag.common.dto.CitationDto;
import com.example.airag.eval.client.ChatRpcClient;
import com.example.airag.eval.config.EvalProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 评测：把"感觉还行"换成三个数——Recall@5、忠实度、无答案正确率。
 * <p>
 * 微服务化改造：问答/Agent 的执行全部经 {@link ChatRpcClient} 调 chat-service，
 * 判卷用本服务自己的 ChatClient（独立 prompt，避免自评偏袒）。
 */
@Service
public class EvalServiceImpl implements EvalService {

    private static final Logger log = LoggerFactory.getLogger(EvalServiceImpl.class);

    private static final String JUDGE_PROMPT = """
            你是严格的事实审核员。给定【资料】和【回答】，判断回答中的每一条陈述是否都能在资料里找到依据。

            判定规则：
            - 同义改写、换行、分点，不算编造
            - 基于资料的合理归纳、换算，不算编造
            - 资料里没有出现的具体数字、承诺、政策、时间，算编造
            - 只要有一处编造，faithful 就是 false

            只输出 JSON，不要任何多余文字：
            {"faithful": true, "unsupported": ["原句"]}
            """;

    private final ChatClient chatClient;
    private final ChatRpcClient chat;
    private final EvalProperties props;
    private final ObjectMapper om;

    private volatile String status = "IDLE";
    private volatile int done;
    private volatile int total;
    private volatile String reportPath = "";
    private volatile String error = "";
    private volatile List<Report> lastReports = List.of();

    private volatile String agentStatus = "IDLE";
    private volatile int agentDone;
    private volatile int agentTotal;
    private volatile String agentReport = "";
    private volatile String agentError = "";

    private volatile String fcStatus = "IDLE";
    private volatile int fcDone;
    private volatile int fcTotal;
    private volatile String fcReport = "";
    private volatile String fcError = "";

    public EvalServiceImpl(ChatClient chatClient, ChatRpcClient chat, EvalProperties props, ObjectMapper om) {
        this.chatClient = chatClient;
        this.chat = chat;
        this.props = props;
        this.om = om;
    }

    private Path evalDir() {
        return Path.of(props.evalDir());
    }

    @Override
    public void markFailed(String message) {
        this.error = message == null ? "unknown" : message;
        this.status = "FAILED";
    }

    @Override
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", status);
        m.put("done", done);
        m.put("total", total);
        m.put("reportPath", reportPath);
        m.put("error", error);
        m.put("reports", lastReports);
        return m;
    }

    @Override
    public List<Case> loadDataset(Path file) throws IOException {
        List<Case> list = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.isBlank()) continue;
            list.add(om.readValue(line, Case.class));
        }
        log.info("dataset loaded: {} cases from {}", list.size(), file);
        return list;
    }

    /** 四组消融：A 基线 / B 混合检索 / C 重排 / D 全开 */
    @Override
    public synchronized String runAll() throws IOException {
        Path dataset = evalDir().resolve("dataset.jsonl");
        List<Case> cases = loadDataset(dataset);

        String[][] variants = {
                {"A_向量基线", "false", "false"},
                {"B_混合检索", "true", "false"},
                {"C_重排", "false", "true"},
                {"D_混合+重排", "true", "true"},
        };

        status = "RUNNING";
        error = "";
        done = 0;
        total = cases.size() * variants.length;
        lastReports = List.of();

        List<Report> reports = new ArrayList<>();
        Map<String, List<CaseResult>> details = new LinkedHashMap<>();

        for (String[] v : variants) {
            boolean hybrid = Boolean.parseBoolean(v[1]);
            boolean rerank = Boolean.parseBoolean(v[2]);
            List<CaseResult> results = new ArrayList<>();
            for (Case c : cases) {
                results.add(runOne(c, hybrid, rerank));
                done++;
            }
            details.put(v[0], results);
            reports.add(aggregate(v[0], hybrid, rerank, results, cases));
            lastReports = List.copyOf(reports);
            log.info("variant {} finished: {}", v[0], reports.get(reports.size() - 1));
        }

        String md = render(reports, details, cases);
        Files.createDirectories(evalDir());
        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"));
        Path out = evalDir().resolve("report-" + ts + ".md");
        Files.writeString(out, md, StandardCharsets.UTF_8);

        // 同时落一份机器可读的 JSON：基线比对脚本不该去解析 Markdown 的表格
        Map<String, Object> machine = new LinkedHashMap<>();
        machine.put("generatedAt", LocalDateTime.now()
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        machine.put("dataset", "dataset.jsonl");
        machine.put("cases", cases.size());
        machine.put("group", "ablation");
        machine.put("variants", reports);
        Path outJson = evalDir().resolve("report-" + ts + ".json");
        Files.writeString(outJson, om.writerWithDefaultPrettyPrinter().writeValueAsString(machine),
                StandardCharsets.UTF_8);

        reportPath = out.toAbsolutePath().toString();
        status = "DONE";
        log.info("eval done, report={}", reportPath);
        return reportPath;
    }

    private CaseResult runOne(Case c, boolean hybrid, boolean rerank) {
        long t0 = System.currentTimeMillis();
        String answer = "";
        List<String> sources = List.of();
        List<CitationDto> citations = List.of();
        try {
            AskResponse a = chat.ask(c.question(), hybrid, rerank);
            answer = a.answer() == null ? "" : a.answer();
            citations = a.citations() == null ? List.of() : a.citations();
            sources = citations.stream().map(CitationDto::source).distinct().toList();
        } catch (Exception e) {
            log.warn("case {} failed: {}", c.id(), e.getMessage());
            answer = "【执行失败】" + e.getMessage();
        }
        long cost = System.currentTimeMillis() - t0;

        boolean noAnswer = "no_answer".equals(c.type());
        boolean noAnswerOk = !noAnswer || answer.contains("未找到");

        boolean recallHit = !noAnswer && citations.stream()
                .anyMatch(ct -> matched(c.expected_answer(), ct.text()));
        boolean correct = !noAnswer && !answer.isBlank() && judgeCovered(c.question(), c.expected_answer(), answer);
        double faithful = citations.isEmpty()
                ? (answer.contains("未找到") ? 1.0 : 0.0)
                : judge(answer, citations);

        ChatRpcClient.VerifyResult v = verifyOf(answer, citations);

        return new CaseResult(c.id(), c.question(), c.type(), recallHit, correct, noAnswerOk,
                faithful, v.citationPrecision(), v.hallucinationRate(), v.sentences(),
                cost, sources, answer);
    }

    /** 引用校验结果，与主链路解耦：校验本身失败不能拖垮整轮评测 */
    private ChatRpcClient.VerifyResult verifyOf(String answer, List<CitationDto> citations) {
        if (answer == null || answer.isBlank() || answer.startsWith("【执行失败】")) {
            return ChatRpcClient.VerifyResult.empty();
        }
        return chat.verify(answer, citations);
    }

    /** 判卷：只判"关键信息有没有被回答覆盖" */
    private boolean judgeCovered(String question, String expected, String answer) {
        if (expected == null || expected.isBlank()) return false;
        try {
            String out = chatClient.prompt()
                    .system("你是判卷人。给定【问题】【参考答案】【回答】，判断回答是否覆盖了参考答案的关键信息。"
                            + "允许同义改写、允许比参考答案更详细；只要关键信息缺失或说反了就算未覆盖。"
                            + "只输出 JSON：{\"covered\": true} 或 {\"covered\": false}")
                    .user("【问题】" + question + "\n【参考答案】" + expected + "\n【回答】" + answer)
                    .call()
                    .content();
            String json = out.substring(out.indexOf('{'), out.lastIndexOf('}') + 1);
            return om.readTree(json).path("covered").asBoolean(false);
        } catch (Exception e) {
            log.warn("judgeCovered failed: {}", e.getMessage());
            return false;
        }
    }

    private static final java.util.regex.Pattern FACT = java.util.regex.Pattern.compile(
            "[0-9]+(?:\\.[0-9]+)?(?:个月|个|秒|ms|MB|GB|%|次|年|天|小时)|" +
                    "[A-Za-z][A-Za-z0-9_.]{2,}");

    private static boolean matched(String expected, String text) {
        if (expected == null || expected.isBlank() || text == null) return false;
        String t = norm(text);
        for (String fact : keyFacts(expected)) {
            if (t.contains(fact)) return true;
        }
        return coverage(expected, text) >= 0.7;
    }

    private static List<String> keyFacts(String expected) {
        List<String> out = new ArrayList<>();
        var m = FACT.matcher(norm(expected));
        while (m.find()) {
            String f = norm(m.group());
            if (f.length() >= 3) out.add(f);
        }
        return out;
    }

    private static String norm(String s) {
        return s.toLowerCase().replaceAll("[\\s，。、；：？！,.;:?!()（）\"'“”‘’]", "");
    }

    private static double coverage(String expected, String text) {
        String e = norm(expected);
        String t = norm(text);
        if (e.isEmpty()) return 0;
        int total = 0, hit = 0;
        for (int i = 0; i + 1 < e.length(); i++) {
            total++;
            if (t.contains(e.substring(i, i + 2))) hit++;
        }
        return total == 0 ? 0 : (double) hit / total;
    }

    private double judge(String answer, List<CitationDto> citations) {
        try {
            String material = citations.stream()
                    .map(c -> "[" + c.source() + "]\n" + c.text())
                    .collect(Collectors.joining("\n\n"));
            if (material.isBlank()) return 0.0;
            String out = chatClient.prompt()
                    .system(JUDGE_PROMPT)
                    .user("【资料】\n" + material + "\n\n【回答】\n" + answer)
                    .call()
                    .content();
            String json = out.substring(out.indexOf('{'), out.lastIndexOf('}') + 1);
            return om.readTree(json).path("faithful").asBoolean(false) ? 1.0 : 0.0;
        } catch (Exception e) {
            log.warn("judge failed: {}", e.getMessage());
            return 0.0;
        }
    }

    private Report aggregate(String variant, boolean hybrid, boolean rerank,
                             List<CaseResult> rs, List<Case> cs) {
        Map<String, Case> byId = cs.stream()
                .filter(c -> c.id() != null)
                .collect(Collectors.toMap(Case::id, c -> c, (a, b) -> a));
        // 原实现直接 byId.get(r.id()).expected_sources()：数据集里 id 写错 / 重复 / 缺 expected_sources
        // 会直接 NPE 把整轮评测打挂（后台线程里抛，前端只看到 RUNNING 卡死）。这里按"缺就跳过"处理。
        List<CaseResult> withAnswer = rs.stream()
                .filter(r -> {
                    Case c = byId.get(r.id());
                    return c != null && c.expected_sources() != null && !c.expected_sources().isEmpty();
                }).toList();
        List<CaseResult> noAns = rs.stream()
                .filter(r -> {
                    Case c = byId.get(r.id());
                    return c != null && "no_answer".equals(c.type());
                }).toList();

        double recall = withAnswer.isEmpty() ? 1
                : withAnswer.stream().filter(CaseResult::recallHit).count() / (double) withAnswer.size();
        double answerRate = withAnswer.isEmpty() ? 1
                : withAnswer.stream().filter(CaseResult::correct).count() / (double) withAnswer.size();
        double noAnswer = noAns.isEmpty() ? 1
                : noAns.stream().filter(CaseResult::noAnswerOk).count() / (double) noAns.size();
        double faithful = rs.stream().mapToDouble(CaseResult::faithful).average().orElse(0);

        List<Long> lat = rs.stream().map(CaseResult::latencyMs).sorted().toList();
        long p95 = lat.isEmpty() ? 0
                : lat.get(Math.max(0, Math.min(lat.size() - 1, (int) Math.ceil(lat.size() * 0.95) - 1)));
        long avg = (long) lat.stream().mapToLong(Long::longValue).average().orElse(0);

        // 幻觉指标只统计"真的判定过"的 case（校验失败、失败答案不进分母）
        List<CaseResult> judged = rs.stream().filter(r -> r.verifiedSentences() > 0).toList();
        double cp = judged.isEmpty() ? 0
                : judged.stream().mapToDouble(CaseResult::citationPrecision).average().orElse(0);
        double hr = judged.isEmpty() ? 0
                : judged.stream().mapToDouble(CaseResult::hallucinationRate).average().orElse(0);

        return new Report(variant, hybrid, rerank, round(recall), round(answerRate), round(faithful),
                round(noAnswer), round(cp), round(hr), judged.size(), p95, avg, rs.size());
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    /** 报告渲染（包内可见：单测要直接验列头与数字格式，不必启动服务） */
    String render(List<Report> reports, Map<String, List<CaseResult>> details, List<Case> cases) {
        StringBuilder sb = new StringBuilder();
        sb.append("# RAG 评测报告\n\n")
                .append("- 生成时间：").append(LocalDateTime.now()
                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))).append('\n')
                .append("- 评测集：").append(cases.size()).append(" 条（事实/归纳/跨段落/无答案）\n")
                .append("- 配置：chunk=").append(props.chunkSize())
                .append("/").append(props.chunkOverlap())
                .append("，topK=").append(props.topK())
                .append("，候选=").append(props.candidateK())
                .append("，rerank=").append(props.rerankModel()).append("\n\n");

        sb.append("## 一、对比总表\n\n")
                .append("| 组 | 混合检索 | 重排 | Recall@5 | 答案正确率 | 忠实度 | 引用精确率 | 幻觉率 | 无答案正确率 | P95 | 平均耗时 |\n")
                .append("|---|---|---|---|---|---|---|---|---|---|---|\n");
        for (Report r : reports) {
            sb.append(String.format("| %s | %s | %s | %.2f | %.2f | %.2f | %.2f | %.2f | %.2f | %dms | %dms |%n",
                    r.variant(), r.hybrid() ? "开" : "关", r.rerank() ? "开" : "关",
                    r.recall(), r.correct(), r.faithful(),
                    r.citationPrecision(), r.hallucinationRate(),
                    r.noAnswer(), r.p95(), r.avgMs()));
        }
        sb.append("\n> 引用精确率 / 幻觉率来自 chat-service 的确定性引用校验（逐句 bigram 覆盖率 + 数字一致性，零模型调用），")
                .append("统计口径见各组「判定样本」；忠实度是同一条 case 上 LLM 判官的语义判定，两者互补不是替代。\n");
        for (Report r : reports) {
            sb.append("- ").append(r.variant()).append("：幻觉指标判定样本 ")
                    .append(r.hallucinationJudged()).append("/").append(r.cases()).append(" 条\n");
        }

        sb.append("\n## 二、Bad case 明细\n\n");
        for (Map.Entry<String, List<CaseResult>> e : details.entrySet()) {
            List<CaseResult> bad = e.getValue().stream()
                    .filter(r -> "no_answer".equals(r.type())
                            ? !r.noAnswerOk()
                            : (!r.recallHit() || !r.correct() || r.faithful() < 1.0))
                    .toList();
            sb.append("### ").append(e.getKey()).append("（").append(bad.size()).append(" 条待分析）\n\n");
            if (bad.isEmpty()) {
                sb.append("无\n\n");
                continue;
            }
            for (CaseResult r : bad) {
                sb.append("- **").append(r.id()).append("** ").append(r.question())
                        .append(" ｜ recall=").append(r.recallHit())
                        .append("，correct=").append(r.correct())
                        .append("，noAnswer=").append(r.noAnswerOk())
                        .append("，faithful=").append(r.faithful())
                        .append("，命中=").append(r.hitSources())
                        .append("\n  - 回答：")
                        .append(r.answer().replaceAll("\\s+", " "))
                        .append("\n");
            }
            sb.append('\n');
        }

        sb.append("## 三、怎么读这张表\n\n")
                .append("- Recall 只统计有标准答案的题；无答案正确率只统计 no_answer 题，两者分母不同，别混看。\n")
                .append("- 忠实度低而 Recall 高：检索对了但模型在自由发挥，要收紧 prompt 或降温度。\n")
                .append("- Recall 低而忠实度高：模型很老实，但没找到资料，问题在召回/切分，不在生成。\n")
                .append("- **引用精确率低**：句子标了引用但引文里找不到对应表述，属于「编造出处」，比没有引用更危险。\n")
                .append("- **幻觉率高但忠实度高**：语义没错，是列表承接句/归纳句没标来源——属于表述问题，不是事实问题。\n")
                .append("- 对比 B/C/D 三组可以归因：分数主要由哪个模块贡献，代价（P95）是多少。\n");
        return sb.toString();
    }

    /* ======================= Agent 对照实验 ======================= */

    @Override
    public Map<String, Object> agentStatus() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", agentStatus);
        m.put("done", agentDone);
        m.put("total", agentTotal);
        m.put("reportPath", agentReport);
        m.put("error", agentError);
        return m;
    }

    @Override
    public void markAgentFailed(String message) {
        this.agentError = message == null ? "unknown" : message;
        this.agentStatus = "FAILED";
    }

    @Override
    public synchronized String runAgentCompare() throws IOException {
        Path dataset = evalDir().resolve("dataset-multihop.jsonl");
        List<Case> cases = loadDataset(dataset);

        agentStatus = "RUNNING";
        agentError = "";
        agentDone = 0;
        agentTotal = cases.size() * 2;

        List<CaseResult> base = new ArrayList<>();
        List<CaseResult> ag = new ArrayList<>();
        List<Integer> agSteps = new ArrayList<>();

        for (Case c : cases) {
            base.add(runOne(c, true, true));
            agentDone++;
        }
        for (Case c : cases) {
            long t0 = System.currentTimeMillis();
            String answer = "";
            List<CitationDto> cites = List.of();
            int steps = 0;
            try {
                AgentSolveResponse s = chat.solve(c.question(), "react");
                answer = s.answer();
                cites = s.citations();
                steps = s.steps();
            } catch (Exception e) {
                log.warn("agent case {} failed: {}", c.id(), e.getMessage());
                answer = "【执行失败】" + e.getMessage();
            }
            long cost = System.currentTimeMillis() - t0;
            ag.add(score(c, answer, cites, cost));
            agSteps.add(steps);
            agentDone++;
        }

        String md = renderAgentCompare(cases, base, ag, agSteps);
        Files.createDirectories(evalDir());
        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"));
        Path out = evalDir().resolve("report-agent-" + ts + ".md");
        Files.writeString(out, md, StandardCharsets.UTF_8);

        agentReport = out.toAbsolutePath().toString();
        agentStatus = "DONE";
        return agentReport;
    }

    private String renderAgentCompare(List<Case> cases, List<CaseResult> base,
                                      List<CaseResult> ag, List<Integer> steps) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 固定链路 vs Agent 对照实验（多跳题集）\n\n")
                .append("数据集：`dataset-multihop.jsonl`（").append(cases.size()).append(" 条，每题必须查两处才能答全）\n\n")
                .append("基线：固定链路 D 组（混合检索 + 重排）。\n\n")
                .append("生成时间：").append(LocalDateTime.now()
                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))).append("\n\n");

        sb.append("## 一、逐题对比\n\n")
                .append("| # | 问题 | 固定链路 | Agent | 步数 | 耗时(基线/Agent) |\n")
                .append("|---|---|---|---|---|---|\n");
        for (int i = 0; i < cases.size(); i++) {
            Case c = cases.get(i);
            CaseResult b = base.get(i);
            CaseResult a = ag.get(i);
            sb.append("| ").append(c.id()).append(" | ")
                    .append(c.question().length() > 26 ? c.question().substring(0, 26) + "…" : c.question()).append(" | ")
                    .append(b.correct() ? "✅" : "❌").append(" | ")
                    .append(a.correct() ? "✅" : "❌").append(" | ")
                    .append(steps.get(i)).append(" | ")
                    .append(b.latencyMs()).append(" / ").append(a.latencyMs()).append(" ms |\n");
        }

        long baseOk = base.stream().filter(CaseResult::correct).count();
        long agOk = ag.stream().filter(CaseResult::correct).count();
        double baseCost = base.stream().mapToLong(CaseResult::latencyMs).average().orElse(0);
        double agCost = ag.stream().mapToLong(CaseResult::latencyMs).average().orElse(0);
        double stepAvg = steps.stream().mapToInt(Integer::intValue).average().orElse(0);
        double baseFaith = base.stream().mapToDouble(CaseResult::faithful).average().orElse(0);
        double agFaith = ag.stream().mapToDouble(CaseResult::faithful).average().orElse(0);

        sb.append("\n## 二、汇总\n\n")
                .append("| 指标 | 固定链路 D | Agent |\n|---|---|---|\n")
                .append("| 答对 | ").append(baseOk).append("/").append(cases.size())
                .append(" | ").append(agOk).append("/").append(cases.size()).append(" |\n")
                .append("| 准确率 | ").append(fmt((double) baseOk / cases.size()))
                .append(" | ").append(fmt((double) agOk / cases.size())).append(" |\n")
                .append("| 平均忠实度 | ").append(fmt(baseFaith)).append(" | ").append(fmt(agFaith)).append(" |\n")
                .append("| 平均耗时 | ").append(Math.round(baseCost)).append(" ms | ")
                .append(Math.round(agCost)).append(" ms |\n")
                .append("| 平均步数 | 1（固定） | ").append(fmt(stepAvg)).append(" |\n");

        sb.append("\n## 三、逐题回答（人工复盘用）\n\n");
        for (int i = 0; i < cases.size(); i++) {
            Case c = cases.get(i);
            sb.append("### ").append(c.id()).append(" ").append(c.question()).append("\n\n")
                    .append("**参考答案**：").append(c.expected_answer()).append("\n\n")
                    .append("**固定链路（").append(base.get(i).latencyMs()).append("ms）**：\n\n")
                    .append(base.get(i).answer()).append("\n\n")
                    .append("**Agent（").append(ag.get(i).latencyMs()).append("ms，")
                    .append(steps.get(i)).append(" 步）**：\n\n").append(ag.get(i).answer()).append("\n\n---\n\n");
        }
        return sb.toString();
    }

    /* ======================= A6 三向对照 ======================= */

    @Override
    public Map<String, Object> fcStatus() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", fcStatus);
        m.put("done", fcDone);
        m.put("total", fcTotal);
        m.put("reportPath", fcReport);
        m.put("error", fcError);
        return m;
    }

    @Override
    public void markFcFailed(String message) {
        this.fcError = message == null ? "unknown" : message;
        this.fcStatus = "FAILED";
    }

    @Override
    public synchronized String runFcCompare() throws IOException {
        Path dataset = evalDir().resolve("dataset-multihop.jsonl");
        List<Case> cases = loadDataset(dataset);

        fcStatus = "RUNNING";
        fcError = "";
        fcDone = 0;
        fcTotal = cases.size() * 3;

        List<CaseResult> base = new ArrayList<>();
        List<CaseResult> react = new ArrayList<>();
        List<CaseResult> fc = new ArrayList<>();
        List<Integer> reactSteps = new ArrayList<>();
        List<Integer> fcCalls = new ArrayList<>();

        for (Case c : cases) {
            base.add(runOne(c, true, true));
            fcDone++;
        }
        for (Case c : cases) {
            long t0 = System.currentTimeMillis();
            AgentSolveResponse r = chat.solve(c.question(), "react");
            react.add(score(c, r.answer(), r.citations(), System.currentTimeMillis() - t0));
            reactSteps.add(r.steps());
            fcDone++;
        }
        for (Case c : cases) {
            long t0 = System.currentTimeMillis();
            AgentSolveResponse r = chat.solve(c.question(), "fc");
            fc.add(score(c, r.answer(), r.citations(), System.currentTimeMillis() - t0));
            fcCalls.add(r.steps());
            fcDone++;
        }

        String md = renderFcCompare(cases, base, react, fc, reactSteps, fcCalls);
        Files.createDirectories(evalDir());
        String ts = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm"));
        Path out = evalDir().resolve("report-fc-" + ts + ".md");
        Files.writeString(out, md, StandardCharsets.UTF_8);

        fcReport = out.toAbsolutePath().toString();
        fcStatus = "DONE";
        return fcReport;
    }

    private CaseResult score(Case c, String answer, List<CitationDto> cites, long cost) {
        boolean recallHit = cites.stream().anyMatch(ct -> matched(c.expected_answer(), ct.text()));
        boolean correct = !answer.isBlank() && judgeCovered(c.question(), c.expected_answer(), answer);
        double faithful = cites.isEmpty()
                ? (answer.contains("未找到") || answer.contains("没有相关内容") ? 1.0 : 0.0)
                : judge(answer, cites);
        ChatRpcClient.VerifyResult v = verifyOf(answer, cites);
        return new CaseResult(c.id(), c.question(), c.type(), recallHit, correct, true,
                faithful, v.citationPrecision(), v.hallucinationRate(), v.sentences(), cost,
                cites.stream().map(CitationDto::source).distinct().toList(), answer);
    }

    private String renderFcCompare(List<Case> cases, List<CaseResult> base, List<CaseResult> react,
                                   List<CaseResult> fc, List<Integer> reactSteps, List<Integer> fcCalls) {
        StringBuilder sb = new StringBuilder();
        sb.append("# 手写 ReAct vs 原生 function calling（A6 对照）\n\n")
                .append("同一套多跳题（`dataset-multihop.jsonl`，").append(cases.size())
                .append(" 条）、同一份判卷 prompt、同一批工具。\n\n")
                .append("唯一变量：**多步循环由谁驱动**。\n\n")
                .append("生成时间：").append(LocalDateTime.now()
                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))).append("\n\n");

        sb.append("## 一、逐题对比\n\n")
                .append("| # | 固定链路 | 手写 ReAct | 原生 FC | 步数 R/F | 耗时 R/F (ms) |\n")
                .append("|---|---|---|---|---|---|\n");
        for (int i = 0; i < cases.size(); i++) {
            sb.append("| ").append(cases.get(i).id()).append(" | ")
                    .append(base.get(i).correct() ? "✅" : "❌").append(" | ")
                    .append(react.get(i).correct() ? "✅" : "❌").append(" | ")
                    .append(fc.get(i).correct() ? "✅" : "❌").append(" | ")
                    .append(reactSteps.get(i)).append("/").append(fcCalls.get(i)).append(" | ")
                    .append(react.get(i).latencyMs()).append("/").append(fc.get(i).latencyMs()).append(" |\n");
        }

        long bOk = base.stream().filter(CaseResult::correct).count();
        long rOk = react.stream().filter(CaseResult::correct).count();
        long fOk = fc.stream().filter(CaseResult::correct).count();
        double bMs = base.stream().mapToLong(CaseResult::latencyMs).average().orElse(0);
        double rMs = react.stream().mapToLong(CaseResult::latencyMs).average().orElse(0);
        double fMs = fc.stream().mapToLong(CaseResult::latencyMs).average().orElse(0);
        double bF = base.stream().mapToDouble(CaseResult::faithful).average().orElse(0);
        double rF = react.stream().mapToDouble(CaseResult::faithful).average().orElse(0);
        double fF = fc.stream().mapToDouble(CaseResult::faithful).average().orElse(0);

        sb.append("\n## 二、汇总\n\n")
                .append("| 指标 | 固定链路 D | 手写 ReAct | 原生 FC |\n|---|---|---|---|\n")
                .append("| 答对 | ").append(bOk).append("/").append(cases.size())
                .append(" | ").append(rOk).append("/").append(cases.size())
                .append(" | ").append(fOk).append("/").append(cases.size()).append(" |\n")
                .append("| 平均忠实度 | ").append(fmt(bF)).append(" | ").append(fmt(rF))
                .append(" | ").append(fmt(fF)).append(" |\n")
                .append("| 平均耗时 | ").append(Math.round(bMs)).append(" ms | ").append(Math.round(rMs))
                .append(" ms | ").append(Math.round(fMs)).append(" ms |\n");
        return sb.toString();
    }

    private static String fmt(double v) {
        return String.format("%.2f", v);
    }
}
