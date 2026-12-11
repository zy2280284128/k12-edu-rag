package com.example.airag.customerService;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * 客服服务：把"问答能力"包装成"客服流程"。
 * <p>
 * 服务边界：
 * - 不自己做检索，也不自己调大模型——问答仍然走 chat-service 的 /api/chat/stream（前端直连网关）；
 * - 只负责客服流程本身：欢迎话术与快捷问题、转人工工单、满意度评价、服务统计。
 * <p>
 * 这样切的理由：客服的业务价值在"兜底与闭环"，而不在"再实现一遍 RAG"。
 * 如果这里也写一套检索+生成，两套链路的提示词、阈值、引用校验会立刻分叉，
 * 用户看到的答案和评测量到的答案就不再是同一个东西。
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableAsync   // 问答日志异步落库：写日志失败不该让用户多等一次
public class CustomerApplication {

    public static void main(String[] args) {
        SpringApplication.run(CustomerApplication.class, args);
    }
}