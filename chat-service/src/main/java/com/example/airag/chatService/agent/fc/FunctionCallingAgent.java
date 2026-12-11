package com.example.airag.chatService.agent.fc;

import com.example.airag.chatService.chat.ConversationStore;
import com.example.airag.chatService.client.KnowledgeClient;
import com.example.airag.chatService.prompt.PromptRegistry;
import com.example.airag.chatService.service.RagChatService.Citation;
import com.example.airag.chatService.service.RuntimeFlags;
import com.example.airag.chatService.trace.Trace;
import com.example.airag.chatService.trace.TraceWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 原生 function calling 版 Agent：循环由框架驱动，工具记账在 FcTools。 */
@Service
public class FunctionCallingAgent {

    private static final Logger log = LoggerFactory.getLogger(FunctionCallingAgent.class);
    private static final String PROMPT = "fc.zh.v1";

    private final ChatClient chatClient;
    private final PromptRegistry prompts;
    private final KnowledgeClient knowledge;
    private final RuntimeFlags flags;
    private final ConversationStore conversations;
    private final TraceWriter traces;

    public FunctionCallingAgent(ChatClient chatClient, PromptRegistry prompts, KnowledgeClient knowledge,
                                RuntimeFlags flags, ConversationStore conversations, TraceWriter traces) {
        this.chatClient = chatClient;
        this.prompts = prompts;
        this.knowledge = knowledge;
        this.flags = flags;
        this.conversations = conversations;
        this.traces = traces;
    }

    public record Result(String answer, List<Citation> citations, List<Map<String, Object>> calls, long ms) {
    }

    public Result solve(String question) { return solve(question, null); }

    public Result solve(String question, Set<String> scope) {
        Trace trace = new Trace(UUID.randomUUID().toString().substring(0, 8), null, question);
        FcTools tools = new FcTools(knowledge, flags, scope);

        long t0 = System.currentTimeMillis();
        String answer;
        try {
            String system = prompts.render(PROMPT, Map.of());
            answer = chatClient.prompt()
                    .system(system)
                    .user(question)
                    .tools(tools)
                    .call()
                    .content();
        } catch (Exception e) {
            log.warn("function-calling failed: {}", e.getMessage());
            answer = "【执行失败】" + e.getMessage();
        }
        long ms = System.currentTimeMillis() - t0;

        trace.step("fc", "toolCalls=" + tools.callCount(), ms + "ms");
        trace.step("answer", null, answer == null ? "empty" : answer.length() + " chars");
        traces.write(trace);
        conversations.appendTurn(null, question, answer);

        return new Result(answer == null ? "" : answer, tools.citations(12), tools.calls(), ms);
    }
}
