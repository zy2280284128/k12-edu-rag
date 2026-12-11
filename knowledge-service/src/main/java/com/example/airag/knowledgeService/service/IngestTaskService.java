package com.example.airag.knowledgeService.service;

import java.nio.file.Path;

/** 异步入库任务服务接口 */
public interface IngestTaskService {

    enum Status { RUNNING, SUCCESS, SKIPPED, FAILED }

    record Task(String id, String fileName, Status status, int chunks, String message,
                long startedAt, long finishedAt) {
        public Task finish(Status st, int chunks, String message) {
            return new Task(id, fileName, st, chunks, message, startedAt, System.currentTimeMillis());
        }
    }

    /** 提交一个已落盘的文件，返回 taskId */
    String submit(Path savedFile);

    Task get(String id);
}
