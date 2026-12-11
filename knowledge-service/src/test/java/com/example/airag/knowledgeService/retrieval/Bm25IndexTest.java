package com.example.airag.knowledgeService.retrieval;

import com.example.airag.knowledgeService.store.Chunk;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * BM25 的手艺全在分词和降噪两处，最容易在"优化检索"时被悄悄改坏，
 * 所以这两条各钉一个断言；另外确认"查不到就返回空"，避免上层拿到脏结果。
 */
class Bm25IndexTest {

    private static Chunk chunk(String id, String text) {
        return new Chunk(id, "测试文档.md", 0, text);
    }

    @Test
    @DisplayName("中文按 bigram 切：保修期 → 保修 / 修期")
    void tokenizeCjkBigram() {
        assertThat(Bm25Index.tokenize("保修期")).containsExactly("保修", "修期");
    }

    @Test
    @DisplayName("单字保留，英文与数字按整词小写（型号、错误码要原样命中）")
    void tokenizeLatin() {
        List<String> t = Bm25Index.tokenize("Sentinel 报 Error-500");
        assertThat(t).contains("sentinel", "error", "500");
    }

    @Test
    @DisplayName("检索命中：关键词召回把对应片段排到第一")
    void searchRanksMatchingChunk() {
        Bm25Index index = Bm25Index.of(List.of(
                chunk("c1", "滑动窗口默认把一秒切成两个 500 毫秒窗口"),
                chunk("c2", "屏幕碎裂不属于保修范围，需要付费维修")));

        List<Map.Entry<String, Double>> hits = index.search("屏幕碎裂保修", 10);

        assertThat(hits).isNotEmpty();
        assertThat(hits.get(0).getKey()).isEqualTo("c2");
        assertThat(hits.get(0).getValue()).isPositive();
    }

    @Test
    @DisplayName("df 超过 25% 的高频二元组不参与打分（纯 bigram 最大的噪声来源）")
    void highDfTermsAreIgnored() {
        List<Chunk> chunks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            chunks.add(chunk("c" + i, "我们可以这样理解问题"));
        }
        chunks.add(chunk("c6", "整机保修期为十二个月"));
        Bm25Index index = Bm25Index.of(chunks);

        // "可以" 出现在 6/7 的片里，属于噪声词，单查它应当没有任何结果
        assertThat(index.search("可以", 5)).isEmpty();
        // 而只出现在一篇里的词照常命中
        assertThat(index.search("保修期", 5)).hasSize(1);
    }

    @Test
    @DisplayName("语料里没有的词返回空列表，不是抛异常也不是全量返回")
    void unknownTermReturnsEmpty() {
        Bm25Index index = Bm25Index.of(List.of(chunk("c1", "整机保修期为十二个月")));
        assertThat(index.search("量子纠缠", 5)).isEmpty();
    }

    @Test
    @DisplayName("索引自带正文：chunk(id) 可直接取回，未知 id 返回 null")
    void chunkLookup() {
        Bm25Index index = Bm25Index.of(List.of(chunk("c1", "整机保修期为十二个月")));
        assertThat(index.size()).isEqualTo(1);
        assertThat(index.chunk("c1").text()).isEqualTo("整机保修期为十二个月");
        assertThat(index.chunk("nope")).isNull();
        assertThat(index.chunk(null)).isNull();
    }
}