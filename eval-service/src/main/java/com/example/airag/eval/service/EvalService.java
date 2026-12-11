package com.example.airag.eval.service;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/** 评测服务接口：消融实验、Agent 对照、判卷与报告 */
public interface EvalService {

    record Case(String id, String question, String expected_answer,
                List<String> expected_sources, String type) {
    }

    /**
     * 单条结果。
     * <p>
     * citationPrecision / hallucinationRate 是确定性指标（chat-service 的引用校验，不调模型），
     * 与 faithful（LLM 判官）并列：前者回答"每句有没有出处"，后者回答"语义对不对"。
     * 判不了（校验失败、答案为空）时按 1.0 / 0 记，报告中由 judged 数体现样本量。
     */
    record CaseResult(String id, String question, String type,
                      boolean recallHit, boolean correct, boolean noAnswerOk, double faithful,
                      double citationPrecision, double hallucinationRate, int verifiedSentences,
                      long latencyMs, List<String> hitSources, String answer) {
    }

    record Report(String variant, boolean hybrid, boolean rerank,
                  double recall, double correct, double faithful, double noAnswer,
                  double citationPrecision, double hallucinationRate,
                  int hallucinationJudged,
                  long p95, long avgMs, int cases) {
    }

    void markFailed(String message);

    Map<String, Object> status();

    List<Case> loadDataset(Path file) throws IOException;

    String runAll() throws IOException;

    Map<String, Object> agentStatus();

    void markAgentFailed(String message);

    String runAgentCompare() throws IOException;

    Map<String, Object> fcStatus();

    void markFcFailed(String message);

    String runFcCompare() throws IOException;
}
