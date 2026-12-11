package com.example.airag.chatService.trace;

import com.example.airag.chatService.entity.ChatTrace;
import com.example.airag.chatService.mapper.ChatTraceMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Trace 实现：MyBatis-Plus 落库版，替代原 JSONL 文件 + 内存 deque。
 * 写入失败只记 warn 不抛出——埋点是为了观察，不能让问答因观察失败而不可用。
 */
@Repository
public class TraceWriterImpl implements TraceWriter {

    private static final Logger log = LoggerFactory.getLogger(TraceWriterImpl.class);

    private final ChatTraceMapper mapper;
    private final ObjectMapper om;

    public TraceWriterImpl(ChatTraceMapper mapper, ObjectMapper om) {
        this.mapper = mapper;
        this.om = om;
    }

    @Override
    public void write(Trace trace) {
        Map<String, Object> m = trace.toMap();
        try {
            String stepsJson = om.writeValueAsString(trace.steps());
            long totalMs = m.get("totalMs") == null ? 0 : ((Number) m.get("totalMs")).longValue();
            mapper.insert(ChatTrace.builder()
                    .id(trace.getId())
                    .conversationId((String) m.get("cid"))
                    .question((String) m.get("q"))
                    .steps(stepsJson)
                    .totalMs(totalMs)
                    .createdAt(Instant.now())
                    .build());
            log.info("trace {} total={}ms steps={}", trace.getId(), totalMs, trace.steps().size());
        } catch (Exception e) {
            log.warn("trace 写入失败：{}", e.getMessage());
        }
    }

    @Override
    public List<Map<String, Object>> recent(int limit) {
        try {
            return mapper.selectRecent(Math.max(1, limit)).stream()
                    .map(this::toMap).toList();
        } catch (Exception e) {
            log.warn("trace 读取失败：{}", e.getMessage());
            return List.of();
        }
    }

    private Map<String, Object> toMap(ChatTrace e) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", e.getId());
        m.put("cid", e.getConversationId());
        m.put("q", e.getQuestion());
        m.put("totalMs", e.getTotalMs() == null ? 0 : e.getTotalMs());
        try {
            m.put("steps", e.getSteps() == null ? List.of()
                    : om.readValue(e.getSteps(), new TypeReference<List<Map<String, Object>>>() {
                    }));
        } catch (Exception ex) {
            m.put("steps", List.of());
        }
        return m;
    }
}
