package com.example.airag.chatService.cache;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.airag.chatService.entity.AnswerCache;
import com.example.airag.chatService.mapper.AnswerCacheMapper;
import com.example.airag.chatService.service.RagChatService.Citation;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 答案缓存：把"固定问题 + 固定范围 + 同一版索引"的答案存下来，命中直接秒回。
 * <p>
 * 三个刻意的设计：
 * 1. **key 里带范围**：客服页把范围收敛到「客服语料」，同一个问题在全库问答里召回的是别的片，
 *    两者不能共用一条缓存。
 * 2. **key 里带索引版本**：语料一改，版本变，旧条目自然不再命中（不删数据，留着审计）。
 * 3. **失败不阻断**：缓存只是加速器，表没建、库抖了都当 miss 处理，绝不因为缓存把问答打死。
 */
@Component
public class AnswerCacheService {

    private static final Logger log = LoggerFactory.getLogger(AnswerCacheService.class);

    private final AnswerCacheMapper mapper;
    private final ObjectMapper om;
    private final boolean enabled;
    private final long ttlMinutes;

    public AnswerCacheService(AnswerCacheMapper mapper, ObjectMapper om,
                              @Value("${app.rag.answer-cache-enabled:true}") boolean enabled,
                              @Value("${app.rag.answer-cache-ttl-minutes:1440}") long ttlMinutes) {
        this.mapper = mapper;
        this.om = om;
        this.enabled = enabled;
        this.ttlMinutes = ttlMinutes;
    }

    /** 命中返回；未命中、过期、版本不符、异常一律 empty */
    public record Entry(String answer, List<Citation> citations) {
    }

    public boolean enabled() {
        return enabled;
    }

    /** 范围指纹：文档名排序后拼接，保证同一批文档顺序无关 */
    public static String scopeKey(Set<String> sources) {
        if (sources == null || sources.isEmpty()) return "ALL";
        return sources.stream().sorted().collect(Collectors.joining("\u0001"));
    }

    public Optional<Entry> lookup(String scopeKey, String question, String kbVersion) {
        if (!enabled || "unknown".equals(kbVersion)) return Optional.empty();
        try {
            AnswerCache row = mapper.findFresh(key(scopeKey, question), kbVersion);
            if (row == null) {
                log.debug("cache miss key={} ver={}", key(scopeKey, question), kbVersion);
                return Optional.empty();
            }
            if (row.getCreatedAt() != null
                    && Duration.between(row.getCreatedAt(), Instant.now()).toMinutes() > ttlMinutes) {
                return Optional.empty();
            }
            mapper.touch(row.getId());
            List<Citation> cites = row.getCitations() == null || row.getCitations().isBlank()
                    ? List.of()
                    : om.readValue(row.getCitations(), new TypeReference<List<Citation>>() {
            });
            return Optional.of(new Entry(row.getAnswer(), cites));
        } catch (Exception e) {
            log.warn("answer cache lookup failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** 写入（同 key 覆盖）。只存"有引用的正常答案"，拒答不缓存 */
    public void save(String scopeKey, String question, String answer,
                     List<Citation> citations, String kbVersion) {
        if (!enabled || answer == null || answer.isBlank()) return;
        if (citations == null || citations.isEmpty()) return;
        if ("unknown".equals(kbVersion)) return;
        try {
            AnswerCache row = AnswerCache.builder()
                    .cacheKey(key(scopeKey, question))
                    .scopeKey(scopeKey)
                    .question(question)
                    .answer(answer)
                    .citations(om.writeValueAsString(citations))
                    .kbVersion(kbVersion)
                    .hitCount(0)
                    .createdAt(Instant.now())
                    .build();
            mapper.insert(row);
        } catch (Exception e) {
            // 同一个 key 并发写入会撞唯一键：后到的覆盖即可，不影响回答
            try {
                AnswerCache exist = mapper.findFresh(key(scopeKey, question), kbVersion);
                if (exist != null) {
                    exist.setAnswer(answer);
                    exist.setCitations(om.writeValueAsString(citations));
                    exist.setCreatedAt(Instant.now());
                    mapper.updateById(exist);
                }
            } catch (Exception ignore) {
                log.warn("answer cache write failed: {}", e.getMessage());
            }
        }
    }

    /** 清缓存：scopeKey 为 null 时清全部 */
    public int clear(String scopeKey) {
        try {
            LambdaQueryWrapper<AnswerCache> q = new LambdaQueryWrapper<>();
            if (scopeKey != null) q.eq(AnswerCache::getScopeKey, scopeKey);
            return mapper.delete(q);
        } catch (Exception e) {
            log.warn("answer cache clear failed: {}", e.getMessage());
            return 0;
        }
    }

    public Map<String, Object> stats() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", enabled);
        body.put("ttlMinutes", ttlMinutes);
        try {
            List<AnswerCache> all = mapper.selectList(null);
            body.put("entries", all.size());
            body.put("hits", all.stream().mapToInt(r -> r.getHitCount() == null ? 0 : r.getHitCount()).sum());
            body.put("latest", all.stream().map(AnswerCache::getCreatedAt)
                    .filter(java.util.Objects::nonNull).max(Instant::compareTo).orElse(null));
        } catch (Exception e) {
            body.put("error", e.getMessage());
        }
        return body;
    }

    private static String key(String scopeKey, String question) {
        return sha256(scopeKey + "\u0002" + normalize(question)).substring(0, 32);
    }

    /** 归一化：去首尾空白、全角空格、连续空白，以及结尾的问号——"怎么开电子发票？"和"怎么开电子发票"必须同一条 */
    private static String normalize(String q) {
        if (q == null) return "";
        return q.replace('\u3000', ' ').replaceAll("\\s+", " ").strip()
                .replaceAll("[?？!！。.]+$", "");
    }

    private static String sha256(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(d.length * 2);
            for (byte b : d) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }
}