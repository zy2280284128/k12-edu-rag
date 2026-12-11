package com.example.airag.chatService.service;

import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 检索 + 生成编排接口。
 * 流水线：路由 -> 改写 -> 召回 -> （扩展）-> （重排）-> 过滤 -> 装配 -> 生成 -> 引用校验。
 * 检索全部经 KnowledgeClient RPC 取数，本服务不持有索引。
 */
public interface RagChatService {

    record Citation(String source, String chunkId, String text, double similarity) {
    }

    /**
     * @param stream    增量正文
     * @param citations 引用片段
     * @param finalText 流式结束后取完整正文（引用校验用）
     * @param verify    流式结束后取校验结果；无引用/直通回答时为 null
     */
    record RagAnswer(Flux<String> stream, List<Citation> citations,
                     Supplier<String> finalText, Supplier<CitationVerifier.Result> verify) {

        /** 不需要校验的场景（闲聊直通 / 空召回）：控制器按 null 跳过 verify 事件 */
        public RagAnswer(Flux<String> stream, List<Citation> citations) {
            this(stream, citations, null, null);
        }
    }

    RagAnswer ask(String question);

    RagAnswer ask(String question, Set<String> sources);

    RagAnswer ask(String question, Set<String> sources, String conversationId);

    /** eval 服务用：显式指定 hybrid/rerank，覆盖运行期开关（消融实验） */
    RagAnswer ask(String question, Set<String> sources, String conversationId,
                  Boolean hybridOverride, Boolean rerankOverride);
}
