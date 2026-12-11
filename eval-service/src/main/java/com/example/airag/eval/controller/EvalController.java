package com.example.airag.eval.controller;

import com.example.airag.eval.service.EvalService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 评测入口。跑四组消融要十几分钟，必须异步：
 * 同步接口会被网关/浏览器超时掐断，而后台线程不受影响。
 */
@RestController
@RequestMapping("/api/eval")
public class EvalController {

    private static final Logger log = LoggerFactory.getLogger(EvalController.class);

    private final EvalService evalService;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean running = new AtomicBoolean(false);

    public EvalController(EvalService evalService) {
        this.evalService = evalService;
    }

    @PostMapping("/run")
    public Map<String, Object> run() {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!running.compareAndSet(false, true)) {
            body.put("status", "ALREADY_RUNNING");
            body.put("message", "已有一轮评测在跑，用 /api/eval/status 查进度");
            return body;
        }

        pool.submit(() -> {
            try {
                String path = evalService.runAll();
                log.info("eval finished: {}", path);
            } catch (Exception e) {
                log.error("eval failed", e);
                evalService.markFailed(e.getMessage());
            } finally {
                running.set(false);
            }
        });

        body.put("status", "STARTED");
        body.put("message", "已开始，轮询 /api/eval/status 查进度；结果写到 eval/report-*.md");
        return body;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return evalService.status();
    }

    /* ---------- Agent 对照实验 ---------- */

    private final AtomicBoolean agentRunning = new AtomicBoolean(false);

    /**
     * 固定链路 vs Agent，跑 eval/dataset-multihop.jsonl。
     * 单独一个接口而不是塞进 /run：四组消融跑 5~7 分钟，Agent 对照再叠上去就分不清是谁在等谁。
     */
    @PostMapping("/agent")
    public Map<String, Object> runAgent() {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!agentRunning.compareAndSet(false, true)) {
            body.put("status", "ALREADY_RUNNING");
            body.put("message", "已有一轮 Agent 对照在跑，用 /api/eval/agent/status 查进度");
            return body;
        }
        pool.submit(() -> {
            try {
                String path = evalService.runAgentCompare();
                log.info("agent compare finished: {}", path);
            } catch (Exception e) {
                log.error("agent compare failed", e);
                evalService.markAgentFailed(e.getMessage());
            } finally {
                agentRunning.set(false);
            }
        });
        body.put("status", "STARTED");
        body.put("message", "已开始，轮询 /api/eval/agent/status；结果写到 eval/report-agent-*.md");
        return body;
    }

    @GetMapping("/agent/status")
    public Map<String, Object> agentStatus() {
        return evalService.agentStatus();
    }

    /* ---------- A6：三向对照 ---------- */

    private final AtomicBoolean fcRunning = new AtomicBoolean(false);

    /** 固定链路 / 手写 ReAct / 原生 function calling，同一套多跳题 */
    @PostMapping("/fc")
    public Map<String, Object> runFc() {
        Map<String, Object> body = new LinkedHashMap<>();
        if (!fcRunning.compareAndSet(false, true)) {
            body.put("status", "ALREADY_RUNNING");
            body.put("message", "已有一轮三向对照在跑，用 /api/eval/fc/status 查进度");
            return body;
        }
        pool.submit(() -> {
            try {
                String path = evalService.runFcCompare();
                log.info("fc compare finished: {}", path);
            } catch (Exception e) {
                log.error("fc compare failed", e);
                evalService.markFcFailed(e.getMessage());
            } finally {
                fcRunning.set(false);
            }
        });
        body.put("status", "STARTED");
        body.put("message", "已开始，轮询 /api/eval/fc/status；结果写到 eval/report-fc-*.md");
        return body;
    }

    @GetMapping("/fc/status")
    public Map<String, Object> fcStatus() {
        return evalService.fcStatus();
    }
}
