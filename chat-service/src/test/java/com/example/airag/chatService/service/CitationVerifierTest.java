package com.example.airag.chatService.service;

import com.example.airag.chatService.service.RagChatService.Citation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 引用校验的口径回归测试。
 * <p>
 * 为什么这个类值得存在：{@link CitationVerifier} 是纯函数（无 IO、无模型调用），
 * 所以它能把"幻觉判定"这件看起来玄的事钉成断言——这正是它相比 LLM 判官的工程优势。
 * <p>
 * 下面每个用例都对应一次真实调参或线上误判，改阈值/改分支顺序让它们变红，就说明口径被动了。
 */
class CitationVerifierTest {

    private static final String DOC_1 = "整机保修期为 12 个月，自签收之日起计算；人为损坏不在保修范围内。";
    private static final String DOC_2 = "自签收之日起 7 天内可无理由退货，需保持包装完好。";

    private final CitationVerifier verifier = new CitationVerifier();

    private List<Citation> refs() {
        return List.of(
                new Citation("产品手册.md", "c1", DOC_1, 0.91),
                new Citation("售后政策.md", "c2", DOC_2, 0.88));
    }

    private CitationVerifier.Result run(String answer) {
        return verifier.verify(answer, refs());
    }

    @Test
    @DisplayName("空回答：判定 0 句，引用精确率按 1 处理，不抛异常")
    void blankAnswer() {
        CitationVerifier.Result r = verifier.verify("   ", refs());
        assertThat(r.sentences).isZero();
        assertThat(r.citationPrecision).isEqualTo(1.0);
        assertThat(r.hallucinationRate).isZero();
    }

    @Test
    @DisplayName("引用与原文一致：supported，覆盖率为 1，未引用的片段进 unusedCites")
    void supportedSentence() {
        CitationVerifier.Result r = run("整机保修期为 12 个月[1]。");
        assertThat(r.sentences).isEqualTo(1);
        assertThat(r.supported).isEqualTo(1);
        assertThat(r.weak).isZero();
        assertThat(r.detail.get(0).status).isEqualTo("supported");
        assertThat(r.detail.get(0).coverage).isEqualTo(1.0);
        assertThat(r.unusedCites).containsExactly(2);
    }

    @Test
    @DisplayName("数字不符（24 个月 vs 原文 12 个月）：覆盖率可能很高，但必须判 weak")
    void numberMismatch() {
        CitationVerifier.Result r = run("整机保修期为 24 个月[1]。");
        assertThat(r.detail.get(0).status).isEqualTo("weak");
        assertThat(r.detail.get(0).note).contains("数字");
        assertThat(r.weak).isEqualTo(1);
    }

    @Test
    @DisplayName("编号越界：[4] 不存在 → weak + 记入 fabricatedCites，不能被当成拒答放过")
    void fabricatedCitation() {
        CitationVerifier.Result r = run("屏幕碎裂不在保修范围内[4]。");
        CitationVerifier.Sentence s = r.detail.get(0);
        assertThat(s.status).isEqualTo("weak");
        assertThat(s.note).contains("不存在的片段");
        assertThat(r.fabricatedCites).containsExactly(4);
        assertThat(r.refusal).isZero();
    }

    @Test
    @DisplayName("无标记且非拒答：nocite，并计入幻觉率分母")
    void noCitation() {
        CitationVerifier.Result r = run("这是一句没有引用的话。");
        assertThat(r.detail.get(0).status).isEqualTo("nocite");
        assertThat(r.nocite).isEqualTo(1);
        assertThat(r.hallucinationRate).isEqualTo(1.0);
    }

    @Test
    @DisplayName("正确拒答：refusal，不算幻觉（分母也不含它）")
    void refusalIsNotHallucination() {
        CitationVerifier.Result r = run("资料中未找到相关内容。");
        assertThat(r.detail.get(0).status).isEqualTo("refusal");
        assertThat(r.refusal).isEqualTo(1);
        assertThat(r.hallucinationRate).isZero();
    }

    @Test
    @DisplayName("短句（如下：/序号）判 plain，不参与分母，但文本仍回传")
    void shortSentenceIsPlain() {
        CitationVerifier.Result r = run("如下：\n整机保修期为 12 个月[1]。");
        assertThat(r.detail.get(0).status).isEqualTo("plain");
        assertThat(r.sentences).isEqualTo(1);
        assertThat(r.supported).isEqualTo(1);
    }

    @Test
    @DisplayName("分号断句丢引用：承接上一句的引用后仍要通过覆盖率，过了才 supported")
    void inheritPreviousCitation() {
        CitationVerifier.Result r = run("自签收之日起 7 天内可无理由退货[2]。\n包装要保持完好；");
        CitationVerifier.Sentence second = r.detail.get(2);
        assertThat(second.status).isEqualTo("supported");
        assertThat(second.note).contains("上一句");
        assertThat(r.nocite).isZero();
    }

    @Test
    @DisplayName("引用标在末句：前半句可承接后一句，标 note 为「承接后一句引用」")
    void inheritNextCitation() {
        CitationVerifier.Result r = run("包装要保持完好；\n自签收之日起 7 天内可无理由退货[2]。");
        CitationVerifier.Sentence first = r.detail.get(0);
        assertThat(first.status).isEqualTo("supported");
        assertThat(first.note).contains("后一句");
    }

    @Test
    @DisplayName("承接不能洗白：内容与被引片段无关时仍是 nocite")
    void inheritCannotLaunderHallucination() {
        CitationVerifier.Result r = run("整机保修期为 12 个月[1]。\n另外我们提供免费上门安装服务；");
        CitationVerifier.Sentence second = r.detail.get(2);
        assertThat(second.status).isEqualTo("nocite");
        assertThat(r.nocite).isEqualTo(1);
    }

    @Test
    @DisplayName("幻觉率 =(weak+nocite)/判定句数；引用精确率 = supported/(supported+weak)")
    void rates() {
        CitationVerifier.Result r = run("整机保修期为 12 个月[1]。这是一句没有引用的话。");
        assertThat(r.sentences).isEqualTo(2);
        assertThat(r.supported).isEqualTo(1);
        assertThat(r.nocite).isEqualTo(1);
        assertThat(r.hallucinationRate).isEqualTo(0.5);
        assertThat(r.citationPrecision).isEqualTo(1.0);
    }

    @Test
    @DisplayName("引用精确率在存在 weak 时下降：1 supported + 1 weak → 0.5")
    void citationPrecisionDrops() {
        CitationVerifier.Result r = run("整机保修期为 12 个月[1]。整机保修期为 24 个月[1]。\n");
        assertThat(r.supported).isEqualTo(1);
        assertThat(r.weak).isEqualTo(1);
        assertThat(r.citationPrecision).isEqualTo(0.5);
    }

    @Test
    @DisplayName("没有可引用的片段：任何 [n] 都是编造，不能因 refs 为空而 NPE")
    void noCitationsAtAll() {
        CitationVerifier.Result r = verifier.verify("整机保修期为 12 个月[1]。", List.of());
        assertThat(r.fabricatedCites).containsExactly(1);
        assertThat(r.detail.get(0).status).isEqualTo("weak");
    }
}