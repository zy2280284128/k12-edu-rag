package com.example.airag.customerService.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

/**
 * 问答日志：每轮问答落一行到 PG 的 cs_chat_log（远端 127.0.0.1/customerService）。
 * <p>
 * 只记"能统计的骨头"：命中几条依据、是不是兜底、耗时多少。
 * 完整正文留在 Redis 会话里（会过期），这里不重复存——
 * 真要复盘某一轮，拿 conversationId 去会话里翻；过期了就以统计为准，这是刻意的取舍。
 * <p>
 * 写日志失败绝不影响用户拿到答案：异步 + 吞异常。
 */
@Service
public class ChatLogService {

    private static final Logger log = LoggerFactory.getLogger(ChatLogService.class);

    private final JdbcTemplate pg;

    public ChatLogService(@Qualifier("pgJdbc") JdbcTemplate pg) {
        this.pg = pg;
    }

    @Async
    public void record(String conversationId, String question, String answer,
                       int citations, boolean fallback, long latencyMs) {
        try {
            pg.update("""
                    INSERT INTO cs_chat_log(conversation_id, question, answer, citations, fallback, latency_ms)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """, conversationId, question, answer, citations, fallback, (int) latencyMs);
        } catch (Exception e) {
            log.warn("写问答日志失败：{}", e.toString());
        }
    }

    /** 近 N 天兜底率：补语料的直接依据 */
    public java.util.List<java.util.Map<String, Object>> quality(int days) {
        return pg.queryForList("""
                SELECT day, turns, fallbacks, fallback_pct, avg_citations, avg_latency_ms
                  FROM cs_chat_quality
                 WHERE day >= current_date - ?::int
                 ORDER BY day DESC
                """, days);
    }
}