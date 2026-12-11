package com.example.airag.eval.service;

import com.example.airag.eval.config.EvalProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 报告渲染的回归测试。
 * <p>
 * 为什么值得单测：报告是给人看、给脚本比对（eval-guard.ps1）的产物，
 * 列头写错一格、格式串少一个参数，数字就会整体错位——而这种错不会抛异常，只会静默误导。
 */
class EvalServiceImplRenderTest {

    private EvalServiceImpl service() {
        EvalProperties props = new EvalProperties("D:/file/konwledge/eval", "http://localhost:8082",
                800, 350, 5, 20, "BAAI/bge-reranker-v2-m3");
        // 渲染不碰模型与 RPC，这两个依赖传 null 即可
        return new EvalServiceImpl(null, null, props, new ObjectMapper());
    }

    private List<EvalService.Case> cases() {
        return List.of(new EvalService.Case("q001", "问题一", "答案一",
                List.of("RAG项目知识点全景.pdf"), "fact"));
    }

    private EvalService.Report report(String variant) {
        return new EvalService.Report(variant, true, false,
                0.84, 0.80, 0.92, 1.00,   // recall / correct / faithful / noAnswer
                0.95, 0.12, 25,           // citationPrecision / hallucinationRate / judged
                3100, 2400, 25);          // p95 / avgMs / cases
    }

    @Test
    @DisplayName("总表包含引用精确率与幻觉率两列，且列数与数据行一致")
    void rendersNewMetricColumns() {
        Map<String, List<EvalService.CaseResult>> details = new LinkedHashMap<>();
        details.put("A_向量基线", List.of());

        String md = service().render(List.of(report("A_向量基线")), details, cases());

        assertThat(md).contains("引用精确率");
        assertThat(md).contains("幻觉率");
        // 行内容：0.95 / 0.12 必须出现在同一行里
        String row = md.lines().filter(l -> l.startsWith("| A_向量基线")).findFirst().orElseThrow();
        assertThat(row).contains("0.95").contains("0.12").contains("3100ms");
        // 表头 11 列（组/混合/重排/Recall/正确率/忠实度/引用精确率/幻觉率/无答案/P95/耗时）→ 行内 12 个竖线
        assertThat(row.chars().filter(c -> c == '|').count()).isEqualTo(12);
    }

    @Test
    @DisplayName("幻觉指标的判定样本数会写进报告，避免把「没判定」读成「零幻觉」")
    void rendersJudgedSampleCount() {
        Map<String, List<EvalService.CaseResult>> details = new LinkedHashMap<>();
        details.put("A_向量基线", List.of());

        String md = service().render(List.of(report("A_向量基线")), details, cases());

        assertThat(md).contains("幻觉指标判定样本 25/25 条");
    }

    @Test
    @DisplayName("报告要解释两套指标互补，否则读数的人会把忠实度当幻觉率")
    void explainsMetricSemantics() {
        String md = service().render(List.of(report("A_向量基线")), new LinkedHashMap<>(), cases());
        assertThat(md).contains("零模型调用");
        assertThat(md).contains("互补");
    }
}