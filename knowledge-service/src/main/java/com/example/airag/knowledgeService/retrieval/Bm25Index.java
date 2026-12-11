package com.example.airag.knowledgeService.retrieval;

import com.example.airag.knowledgeService.store.Chunk;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 手写 BM25（Okapi）。参数取业界默认：k1=1.5, b=0.75。
 * <p>
 * 为什么手写而不是上 ES：几百片的规模，重建一次只要几十毫秒；
 * 而且不引依赖，编译零风险，面试时每个参数都能讲清楚。
 * <p>
 * 中文为什么用 bigram：不引分词器，"保修期" -> 保修/修期，对短查询的召回接近分词效果。
 * 英文和数字按整词处理（型号、错误码这类精确词必须原样命中）。
 * <p>
 * 不可变对象：每次变更整体重建换引用，避免增量维护 df/avgLen 时改错。
 * <p>
 * 索引内直接持有切片正文与来源：调用方按 chunkId 取正文不再回查数据库。
 * 历史实现里 keywordHits / fuse 每次都 indexStore.all() 全表加载一遍，
 * 等于每个检索请求多一次全表扫描 + 全量对象重建，属于纯浪费。
 */
public final class Bm25Index {

    private static final double K1 = 1.5;
    private static final double B = 0.75;

    private record Doc(String id, String source, int seq, String text, Map<String, Integer> tf, int len) {
        Chunk toChunk() {
            return new Chunk(id, source, seq, text);
        }
    }

    private final List<Doc> docs;
    private final Map<String, Doc> byId;
    private final Map<String, Integer> df;
    private final double avgLen;

    private Bm25Index(List<Doc> docs, Map<String, Doc> byId, Map<String, Integer> df, double avgLen) {
        this.docs = docs;
        this.byId = byId;
        this.df = df;
        this.avgLen = avgLen;
    }

    public static Bm25Index of(List<Chunk> chunks) {
        List<Doc> docs = new ArrayList<>(chunks.size());
        Map<String, Doc> byId = new HashMap<>(Math.max(16, chunks.size() * 2));
        Map<String, Integer> df = new HashMap<>();
        long totalLen = 0;
        for (Chunk c : chunks) {
            List<String> terms = tokenize(c.text());
            Map<String, Integer> tf = new HashMap<>();
            for (String t : terms) tf.merge(t, 1, Integer::sum);
            tf.keySet().forEach(t -> df.merge(t, 1, Integer::sum));
            Doc doc = new Doc(c.id(), c.source(), c.seq(), c.text(), tf, terms.size());
            docs.add(doc);
            byId.put(c.id(), doc);
            totalLen += terms.size();
        }
        double avg = docs.isEmpty() ? 1 : (double) totalLen / docs.size();
        return new Bm25Index(docs, byId, df, avg == 0 ? 1 : avg);
    }

    public int size() {
        return docs.size();
    }

    /** 按 chunkId 取回正文，未命中返回 null。语义等价于原实现的一次 DB 查询，但不再有 IO */
    public Chunk chunk(String chunkId) {
        Doc d = chunkId == null ? null : byId.get(chunkId);
        return d == null ? null : d.toChunk();
    }

    /** 返回 chunkId -> 分数，按分数降序 */
    public List<Map.Entry<String, Double>> search(String query, int topN) {
        List<String> qs = tokenize(query);
        // 高频二元字组（"的是"、"我们"、"可以"）几乎每片都有，idf 接近 0 但仍会累积分数，
        // 是纯 bigram BM25 最大的噪声来源。文档频率超过 25% 的词直接不参与打分。
        // 下限取 1：小语料（<4 片）时 25% 会小于 1，若不设下限，任何只出现在一片里的词
        // 都会被当成噪声剔掉，检索直接空结果——写单测时用 2 片语料撞出来的真问题。
        double dfLimit = Math.max(docs.size() * 0.25, 1.0);
        Map<String, Double> scores = new HashMap<>();
        for (Doc d : docs) {
            double s = 0;
            for (String t : qs) {
                Integer tf = d.tf().get(t);
                if (tf == null) continue;
                int dfi = df.getOrDefault(t, 0);
                if (dfi > dfLimit) continue;
                // idf 用 BM25 标准平滑式
                double idf = Math.log(1 + (docs.size() - dfi + 0.5) / (dfi + 0.5));
                double denom = tf + K1 * (1 - B + B * d.len() / avgLen);
                s += idf * tf * (K1 + 1) / denom;
            }
            if (s > 0) scores.put(d.id(), s);
        }
        return scores.entrySet().stream()
                .sorted(Map.Entry.<String, Double>comparingByValue().reversed())
                .limit(topN)
                .toList();
    }

    /** 中文连续串 -> bigram；单字保留；英文/数字 -> 小写整词 */
    static List<String> tokenize(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;

        StringBuilder cjk = new StringBuilder();
        StringBuilder latin = new StringBuilder();
        for (char ch : text.toCharArray()) {
            if (isCjk(ch)) {
                if (latin.length() > 0) { out.add(latin.toString().toLowerCase()); latin.setLength(0); }
                cjk.append(ch);
            } else if (Character.isLetterOrDigit(ch)) {
                if (cjk.length() > 0) { addBigrams(out, cjk); cjk.setLength(0); }
                latin.append(ch);
            } else {
                if (cjk.length() > 0) { addBigrams(out, cjk); cjk.setLength(0); }
                if (latin.length() > 0) { out.add(latin.toString().toLowerCase()); latin.setLength(0); }
            }
        }
        if (cjk.length() > 0) addBigrams(out, cjk);
        if (latin.length() > 0) out.add(latin.toString().toLowerCase());
        return out;
    }

    private static void addBigrams(List<String> out, StringBuilder run) {
        if (run.length() == 1) { out.add(run.toString()); return; }
        for (int i = 0; i + 1 < run.length(); i++) out.add(run.substring(i, i + 2));
    }

    private static boolean isCjk(char c) {
        return c >= 0x4E00 && c <= 0x9FFF;
    }
}