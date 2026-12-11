package com.example.airag.chatService.trace;

import java.util.List;
import java.util.Map;

/** 流水线 trace 写入/读取接口 */
public interface TraceWriter {

    void write(Trace trace);

    /** 最近 N 条，最新在前 */
    List<Map<String, Object>> recent(int limit);
}
