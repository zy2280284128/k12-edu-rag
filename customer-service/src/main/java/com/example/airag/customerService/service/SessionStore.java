package com.example.airag.customerService.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 会话上下文：只放 Redis（远端 127.0.0.1:6379），7 天过期。
 * <p>
 * 边界很清楚：会话是"可以丢的东西"。客服真正需要留档的是工单和评价（在 PG），
 * 会话正文过期就过期——为了留档把每句话都写进主库，代价是表无限长大、
 * 还得处理隐私清理，收益只是"能翻旧聊天"，不值。
 * <p>
 * 结构：
 *   cs:sessions            zset   会话列表，score = 最后活动时间
 *   cs:sess:{id}           hash   标题 / 创建时间 / 最后活动时间 / 轮数
 *   cs:sess:{id}:msgs      list   逐轮消息（JSON），最多保留最近 200 条
 * <p>
 * 全部操作都吞异常并降级：Redis 挂了的时候，页面应该还能问、还能转人工，
 * 只是"历史会话"变空——不能因为缓存不可用就把客服能力整体停掉。
 */
@Service
public class SessionStore {

    private static final Logger log = LoggerFactory.getLogger(SessionStore.class);
    private static final String ZSET = "cs:sessions";
    private static final int MAX_MESSAGES = 200;

    private final StringRedisTemplate redis;
    private final ObjectMapper json = new ObjectMapper();
    private final Duration ttl;

    public SessionStore(StringRedisTemplate redis,
                        @Value("${app.cs.session-ttl-days:7}") int ttlDays) {
        this.redis = redis;
        this.ttl = Duration.ofDays(ttlDays);
    }

    // ---------------------------------------------------------------- 写入

    /**
     * 记一轮问答。citations 只存标题，不存整段原文——
     * 原文在知识库里，会话里再存一份，改语料后两边就对不上了。
     */
    public void appendTurn(String conversationId, String question, String answer,
                           List<String> citations, boolean fallback, long latencyMs) {
        if (conversationId == null || conversationId.isBlank()) return;
        try {
            String meta = key(conversationId);
            String msgs = meta + ":msgs";
            long now = Instant.now().toEpochMilli();

            if (Boolean.FALSE.equals(redis.hasKey(meta))) {
                Map<String, String> init = new LinkedHashMap<>();
                init.put("title", title(question));
                init.put("createdAt", String.valueOf(now));
                redis.opsForHash().putAll(meta, init);
            }
            redis.opsForHash().put(meta, "updatedAt", String.valueOf(now));
            redis.opsForHash().increment(meta, "turns", 1);

            redis.opsForList().rightPush(msgs, json.writeValueAsString(Map.of(
                    "role", "user", "text", question, "ts", now)));
            Map<String, Object> ai = new LinkedHashMap<>();
            ai.put("role", "ai");
            ai.put("text", answer);
            ai.put("ts", now);
            ai.put("citations", citations == null ? List.of() : citations);
            ai.put("fallback", fallback);
            ai.put("latencyMs", latencyMs);
            redis.opsForList().rightPush(msgs, json.writeValueAsString(ai));

            redis.opsForList().trim(msgs, -MAX_MESSAGES, -1);
            redis.expire(meta, ttl);
            redis.expire(msgs, ttl);

            redis.opsForZSet().add(ZSET, conversationId, now);
            redis.expire(ZSET, ttl);
        } catch (Exception e) {
            log.warn("写入会话失败（Redis 不可用？）：{}", e.toString());
        }
    }

    public boolean rename(String conversationId, String title) {
        if (title == null || title.isBlank()) return false;
        try {
            redis.opsForHash().put(key(conversationId), "title", title.trim());
            redis.expire(key(conversationId), ttl);
            return true;
        } catch (Exception e) {
            log.warn("重命名会话失败：{}", e.toString());
            return false;
        }
    }

    public boolean delete(String conversationId) {
        try {
            redis.delete(key(conversationId));
            redis.delete(key(conversationId) + ":msgs");
            redis.opsForZSet().remove(ZSET, conversationId);
            return true;
        } catch (Exception e) {
            log.warn("删除会话失败：{}", e.toString());
            return false;
        }
    }

    // ---------------------------------------------------------------- 读取

    public List<Map<String, Object>> list(int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            Set<String> ids = redis.opsForZSet().reverseRange(ZSET, 0, Math.max(limit - 1, 0));
            if (ids == null) return out;
            for (String id : ids) {
                Map<Object, Object> h = redis.opsForHash().entries(key(id));
                if (h == null || h.isEmpty()) continue;
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", id);
                m.put("title", h.getOrDefault("title", "新会话"));
                m.put("updatedAt", toLong(h.get("updatedAt")));
                m.put("turns", toLong(h.get("turns")));
                out.add(m);
            }
        } catch (Exception e) {
            log.warn("读取会话列表失败：{}", e.toString());
        }
        return out;
    }

    public Map<String, Object> get(String conversationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", conversationId);
        List<Map<String, Object>> msgs = new ArrayList<>();
        try {
            Map<Object, Object> h = redis.opsForHash().entries(key(conversationId));
            body.put("title", h.getOrDefault("title", "新会话"));
            body.put("updatedAt", toLong(h.get("updatedAt")));
            List<String> raw = redis.opsForList().range(key(conversationId) + ":msgs", 0, -1);
            if (raw != null) {
                for (String s : raw) {
                    msgs.add(json.readValue(s, Map.class));
                }
            }
            body.put("degraded", false);
        } catch (Exception e) {
            log.warn("读取会话失败：{}", e.toString());
            body.put("degraded", true);
        }
        body.put("messages", msgs);
        return body;
    }

    /** 健康检查：Redis 是否可用 */
    public boolean ping() {
        try {
            String pong = redis.execute((org.springframework.data.redis.core.RedisCallback<String>) c ->
                    c.ping());
            return "PONG".equalsIgnoreCase(pong);
        } catch (Exception e) {
            return false;
        }
    }

    private static String key(String id) {
        return "cs:sess:" + id;
    }

    private static String title(String question) {
        String q = question == null ? "新会话" : question.replaceAll("\\s+", " ").trim();
        return q.length() > 24 ? q.substring(0, 24) + "…" : q;
    }

    private static long toLong(Object o) {
        if (o == null) return 0L;
        try {
            return Long.parseLong(o.toString());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}