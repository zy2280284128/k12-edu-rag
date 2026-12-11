package com.example.airag.chatService.controller;

import com.example.airag.chatService.agent.ReActAgent;
import com.example.airag.chatService.agent.fc.FunctionCallingAgent;
import com.example.airag.chatService.client.KnowledgeClient;
import com.example.airag.common.dto.ScopeResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private static final Logger log = LoggerFactory.getLogger(AgentController.class);

    private final ReActAgent agent;
    private final FunctionCallingAgent functionCalling;
    private final KnowledgeClient knowledge;
    private final ObjectMapper om;

    public AgentController(ReActAgent agent, FunctionCallingAgent functionCalling,
                           KnowledgeClient knowledge, ObjectMapper om) {
        this.agent = agent;
        this.functionCalling = functionCalling;
        this.knowledge = knowledge;
        this.om = om;
    }

    public record AgentRequest(String question, String conversationId,
                               List<String> sources, String categoryId) {
    }

    private Set<String> scope(AgentRequest req) {
        ScopeResponse r = knowledge.resolveScope(req.sources(), req.categoryId());
        return r.docs() == null ? null : Set.copyOf(r.docs());
    }

/**
 * 处理流式请求的端点方法，返回一个ServerSentEvent流
 * @param req 包含用户问题的AgentRequest对象
 * @return 返回一个Flux流，包含ServerSentEvent<String>类型的元素
 */
    @PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> stream(@RequestBody AgentRequest req) {
    // 获取并处理用户问题，去除首尾空格
        String q = req.question() == null ? "" : req.question().strip();
    // 如果问题为空，返回错误事件
        if (q.isEmpty()) return Flux.just(event("error", "{\"message\":\"问题不能为空\"}"));
        Set<String> docs;
        try {
        // 获取文档范围
            docs = scope(req);
        } catch (Exception e) {
        // 捕获异常并返回错误事件
            return Flux.just(event("error", toJson(Map.of("message", e.getMessage()))));
        }
    // 创建一个单播的、背压缓冲的Sink
        Sinks.Many<ServerSentEvent<String>> sink = Sinks.many().unicast().onBackpressureBuffer();
    // 使用虚拟线程异步执行agent.run方法
        Thread.startVirtualThread(() -> agent.run(q, req.conversationId(), docs, sink));
    // 返回Sink的Flux视图，设置3分钟超时，并处理可能的错误
        return sink.asFlux()
                .timeout(Duration.ofMinutes(3))
                .onErrorResume(e -> {
                // 记录错误日志并返回错误事件
                    log.error("agent stream failed", e);
                    return Flux.just(event("error", toJson(Map.of("message", "Agent 超时或中断：" + e.getMessage()))));
                });
    }

/**
 * 获取工具列表的接口
 * 返回工具的总数量和工具列表信息
 *
 * @return 包含工具数量和工具列表的Map对象
 */
    @GetMapping("/tools")
    public Map<String, Object> tools() {
    // 调用agent的工具目录方法获取工具列表
        List<Map<String, String>> list = agent.toolCatalog();
    // 返回包含工具数量和工具列表的Map对象
        return Map.of("count", list.size(), "tools", list);
    }

    @PostMapping(value = "/fc/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<String>> fcStream(@RequestBody AgentRequest req) {
        String q = req.question() == null ? "" : req.question().strip();
        if (q.isEmpty()) return Flux.just(event("error", "{\"message\":\"问题不能为空\"}"));
        Set<String> docs;
        try {
            docs = scope(req);
        } catch (Exception e) {
            return Flux.just(event("error", toJson(Map.of("message", e.getMessage()))));
        }
        Sinks.Many<ServerSentEvent<String>> sink = Sinks.many().unicast().onBackpressureBuffer();
        Thread.startVirtualThread(() -> {
            try {
                var r = functionCalling.solve(q, docs);
                int n = 0;
                for (var call : r.calls()) {
                    n++;
                    sink.tryEmitNext(event("tool", toJson(Map.of("n", n, "tool", call.get("tool"),
                            "input", String.valueOf(call.get("input"))))));
                }
                sink.tryEmitNext(event("citations", toJson(Map.of("citations", r.citations()))));
                String answer = r.answer();
                for (int i = 0; i < answer.length(); i += 14) {
                    sink.tryEmitNext(event("token", answer.substring(i, Math.min(answer.length(), i + 14))));
                    Thread.sleep(12);
                }
                sink.tryEmitNext(event("done", "{}"));
            } catch (Exception e) {
                log.error("fc stream failed", e);
                sink.tryEmitNext(event("error", toJson(Map.of("message", "FC 执行失败：" + e.getMessage()))));
            } finally {
                sink.tryEmitComplete();
            }
        });
        return sink.asFlux().timeout(Duration.ofMinutes(3));
    }

    private static ServerSentEvent<String> event(String name, String data) {
        return ServerSentEvent.<String>builder().event(name).data(data).build();
    }

    private String toJson(Object o) {
        try { return om.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }
}
