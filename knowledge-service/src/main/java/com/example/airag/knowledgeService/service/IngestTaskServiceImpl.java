package com.example.airag.knowledgeService.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 异步入库实现：虚拟线程执行解析+向量化，接口立即返回 taskId。
 */
@Service
public class IngestTaskServiceImpl implements IngestTaskService {

    private static final Logger log = LoggerFactory.getLogger(IngestTaskServiceImpl.class);

    /** 任务表上限：只用于前端轮询进度，没有长期保留价值，超了按"最旧的已完成"淘汰 */
    private static final int MAX_TASKS = 200;

    private final Map<String, Task> tasks = new ConcurrentHashMap<>();
    private final IngestService ingestService;
    private final ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();

    public IngestTaskServiceImpl(IngestService ingestService) {
        this.ingestService = ingestService;
    }

    @Override
    public String submit(Path savedFile) {
        prune();
        String id = UUID.randomUUID().toString().substring(0, 8);
        String name = savedFile.getFileName().toString();
        tasks.put(id, new Task(id, name, Status.RUNNING, 0, "解析与向量化中", System.currentTimeMillis(), 0));
        pool.submit(() -> run(id, savedFile));
        return id;
    }

    /**
     * 淘汰旧任务。原来的 tasks 只增不删，长时间运行（或反复上传）会一直涨，
     * 属于典型的慢泄漏；这里只清已结束的，RUNNING 的一条不动。
     */
    private void prune() {
        int over = tasks.size() - MAX_TASKS + 1;
        if (over <= 0) return;
        tasks.entrySet().stream()
                .filter(e -> e.getValue().status() != Status.RUNNING)
                .sorted(Comparator.comparingLong(e -> e.getValue().startedAt()))
                .limit(over)
                .map(Map.Entry::getKey)
                .toList()
                .forEach(tasks::remove);
    }

    private void run(String id, Path file) {
        Task t = tasks.get(id);
        if (t == null) return;
        try {
            IngestService.IngestResult r = ingestService.ingestFile(file, false);
            tasks.put(id, t.finish(r.changed() ? Status.SUCCESS : Status.SKIPPED, r.chunks(), r.message()));
            log.info("task {} done: {} {}", id, file.getFileName(), r.message());
        } catch (Exception e) {
            log.error("task {} failed: {}", id, file.getFileName(), e);
            tasks.put(id, t.finish(Status.FAILED, 0, friendly(e.getMessage())));
        }
    }

    private static String friendly(String raw) {
        if (raw == null) return "解析失败";
        if (raw.contains("401") || raw.contains("Token is invalid")) return "鉴权失败，请检查 API Key";
        if (raw.contains("429")) return "请求过于频繁（429），请稍后重试";
        return raw;
    }

    @Override
    public Task get(String id) {
        return tasks.get(id);
    }
}
