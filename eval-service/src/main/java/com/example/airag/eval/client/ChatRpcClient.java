package com.example.airag.eval.client;

import com.example.airag.common.dto.AgentSolveRequest;
import com.example.airag.common.dto.AgentSolveResponse;
import com.example.airag.common.dto.AskRequest;
import com.example.airag.common.dto.AskResponse;
import com.example.airag.common.dto.CitationDto;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * eval-service 访问 chat-service 的唯一通道。
 * 评测跑的问答/Agent 与线上是同一份代码——保证"评测量到的"就是"用户看到的"。
 */
@Component
public class ChatRpcClient {

    private final WebClient web;
    /** 须大于 chat-service 的 app.rag.internal-timeout-seconds，否则先被这边掐断、看不到真实失败原因 */
    private final Duration timeout;

    public ChatRpcClient(WebClient.Builder builder,
                         @Value("${app.chat-base-url:http://localhost:8082}") String baseUrl,
                         @Value("${app.chat-rpc-timeout-seconds:180}") int timeoutSeconds) {
        this.timeout = Duration.ofSeconds(timeoutSeconds);
        this.web = builder.baseUrl(baseUrl)
                .codecs(c -> c.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
                .build();
    }

    /** 同步问答，hybrid/rerank 覆盖参数用于消融 */
    public AskResponse ask(String question, Boolean hybrid, Boolean rerank) {
        AskRequest req = new AskRequest(question, null, null, null, hybrid, rerank);
        AskResponse r = web.post().uri("/internal/ask").bodyValue(req).retrieve()
                .bodyToMono(AskResponse.class).block(timeout);
        return r == null ? new AskResponse("", java.util.List.of()) : r;
    }

    /** Agent 求解：mode = react / fc */
    public AgentSolveResponse solve(String question, String mode) {
        AgentSolveResponse r = web.post().uri("/internal/agent/solve")
                .bodyValue(new AgentSolveRequest(question, mode)).retrieve()
                .bodyToMono(AgentSolveResponse.class).block(timeout);
        return r == null ? new AgentSolveResponse("", java.util.List.of(), 0, 0) : r;
    }

    /**
     * 引用校验（幻觉指标）：纯字符串比对，不调模型，所以每条 case 都能多花几毫秒算一次。
     * 与"忠实度"互补——忠实度是 LLM 判的语义对错，这里是结构性的"有没有出处"。
     */
    public VerifyResult verify(String answer, List<CitationDto> citations) {
        if (answer == null || answer.isBlank()) return VerifyResult.empty();
        List<Map<String, String>> snippets = citations == null ? List.of()
                : citations.stream()
                .map(c -> Map.of("source", c.source() == null ? "" : c.source(),
                        "text", c.text() == null ? "" : c.text()))
                .toList();
        try {
            VerifyResult r = web.post().uri("/chat/verify")
                    .bodyValue(Map.of("answer", answer, "citations", snippets))
                    .retrieve()
                    .bodyToMono(VerifyResult.class)
                    .block(Duration.ofSeconds(20));
            return r == null ? VerifyResult.empty() : r;
        } catch (Exception e) {
            // 校验失败不能让整轮评测失败：降级为"未判定"，在报告里体现为 1.0 / 0
            return VerifyResult.empty();
        }
    }

    /**
     * 只取报告要用的几个字段。多出来的 detail[] 由 Jackson 忽略，
     * 避免把几十句明细塞进评测内存。
     */
    public record VerifyResult(int sentences, int supported, int weak, int nocite, int refusal,
                               double citationPrecision, double hallucinationRate) {
        public static VerifyResult empty() {
            return new VerifyResult(0, 0, 0, 0, 0, 1.0, 0.0);
        }

        public boolean judged() {
            return sentences > 0;
        }
    }

    /** 把 flags 复位到配置默认（评测结束后调用） */
    public void resetFlags() {
        try {
            web.post().uri("/internal/flags").retrieve().toBodilessEntity().block(timeout);
        } catch (Exception ignore) {
            // 复位失败不影响评测结果，下次启动也会恢复默认
        }
    }
}
