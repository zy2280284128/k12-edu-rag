package com.example.airag.chatService.controller;

import com.example.airag.chatService.agent.ReActAgent;
import com.example.airag.chatService.agent.fc.FunctionCallingAgent;
import com.example.airag.chatService.service.RagChatService;
import com.example.airag.chatService.service.RuntimeFlags;
import com.example.airag.common.dto.AgentSolveRequest;
import com.example.airag.common.dto.AgentSolveResponse;
import com.example.airag.common.dto.AskRequest;
import com.example.airag.common.dto.AskResponse;
import com.example.airag.common.dto.CitationDto;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * chat-service 对内的 RPC：eval-service 批量判卷时调用。
 * 复用与线上完全相同的 RagChatService / Agent，保证"评测量到的"就是"线上跑的"。
 */
@RestController
@RequestMapping("/internal")
public class InternalRpcController {

    private final RagChatService rag;
    private final ReActAgent reactAgent;
    private final FunctionCallingAgent fcAgent;
    private final RuntimeFlags flags;
    /**
     * 同步问答的等待上限。原来是写死的 120s——按云端 API 的秒级响应定，
     * 换成内网 7B 后单题要 80~140s，判卷会整批 DEPENDENCY_UNAVAILABLE，故改为可配。
     */
    private final int timeoutSeconds;

    public InternalRpcController(RagChatService rag, ReActAgent reactAgent,
                                 FunctionCallingAgent fcAgent, RuntimeFlags flags,
                                 @Value("${app.rag.internal-timeout-seconds:120}") int timeoutSeconds) {
        this.rag = rag;
        this.reactAgent = reactAgent;
        this.fcAgent = fcAgent;
        this.flags = flags;
        this.timeoutSeconds = timeoutSeconds;
    }

    /** 同步问答：eval 的四组消融用 hybrid/rerank 覆盖参数 */
    @PostMapping("/ask")
    public AskResponse ask(@RequestBody AskRequest req) {
        var a = rag.ask(req.question(), null, null, req.hybrid(), req.rerank());
        List<String> parts = a.stream().collectList().block(Duration.ofSeconds(timeoutSeconds));
        String answer = parts == null ? "" : String.join("", parts);
        List<CitationDto> cites = a.citations().stream()
                .map(c -> new CitationDto(c.source(), c.chunkId(), c.text(), c.similarity()))
                .toList();
        return new AskResponse(answer == null ? "" : answer, cites);
    }

    /** Agent 同步求解：react 或 fc */
    @PostMapping("/agent/solve")
    public AgentSolveResponse solve(@RequestBody AgentSolveRequest req) {
        String mode = req.mode() == null ? "react" : req.mode();
        if ("fc".equalsIgnoreCase(mode)) {
            FunctionCallingAgent.Result r = fcAgent.solve(req.question());
            return new AgentSolveResponse(r.answer(), toCites(r.citations()), r.calls().size(), r.ms());
        }
        ReActAgent.Solved s = reactAgent.solve(req.question());
        return new AgentSolveResponse(s.answer(), toCites(s.citations()), s.steps(), s.ms());
    }

    /** 运行期开关：eval 不直接改，保留给运维调试 */
    @GetMapping("/flags")
    public Map<String, Object> flags() {
        return Map.of("hybrid", flags.hybrid(), "rerank", flags.rerank());
    }

    @PostMapping("/flags")
    public Map<String, Object> setFlags(@RequestParam(required = false) Boolean hybrid,
                                        @RequestParam(required = false) Boolean rerank) {
        if (hybrid != null || rerank != null) {
            flags.set(hybrid != null ? hybrid : flags.hybrid(),
                    rerank != null ? rerank : flags.rerank());
        }
        return flags();
    }

    private static List<CitationDto> toCites(List<RagChatService.Citation> citations) {
        return citations.stream()
                .map(c -> new CitationDto(c.source(), c.chunkId(), c.text(), c.similarity()))
                .toList();
    }
}
