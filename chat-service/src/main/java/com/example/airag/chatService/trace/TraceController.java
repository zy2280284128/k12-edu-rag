package com.example.airag.chatService.trace;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 最近若干条请求的流水线耗时。排查"为什么这次慢"的第一现场：
 * 先看是哪一步（embedding / rerank / llm）拖的，再决定优化谁。
 */
@RestController
@RequestMapping("/api/trace")
public class TraceController {

    private final TraceWriter writer;

    public TraceController(TraceWriter writer) {
        this.writer = writer;
    }

    @GetMapping("/recent")
    public List<Map<String, Object>> recent(@RequestParam(defaultValue = "10") int limit) {
        return writer.recent(limit);
    }
}