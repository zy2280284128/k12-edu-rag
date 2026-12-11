package com.example.airag.chatService.agent;

import com.example.airag.chatService.chat.ConversationStore;
import com.example.airag.chatService.prompt.PromptRegistry;
import com.example.airag.chatService.service.RagChatService.Citation;
import com.example.airag.chatService.trace.Trace;
import com.example.airag.chatService.trace.TraceWriter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 手写 ReAct 循环：Reason（想）-> Act（调工具）-> Observe（看结果）-> 再想，直到 final。
 * <p>
 * 为什么第一版手写 JSON 协议，而不是直接用 Spring AI 的 .tools()：
 * 1) 手写能把"模型到底输出了什么"完整打出来。function calling 的参数藏在框架里，出问题时只能猜；
 * 2) 协议只有 4 个字段，改起来不用碰框架；
 * 3) 面试时能讲清"循环是我控制的"，而不是"我调了个 API"。
 * 第二版再用原生 function calling 做对照，见方案 M3。
 * <p>
 * 三条硬约束（少一条就会失控）：
 * - 最大步数 5：模型会陷入"再查一次"的循环，必须由代码兜底；
 * - 单步超时：一次 LLM 卡住不能让整个请求挂 5 分钟；
 * - 工具白名单：模型只能调用注册表里的 name，编出来的名字直接拒绝。
 */
@Service
public class ReActAgent {

    private static final Logger log = LoggerFactory.getLogger(ReActAgent.class);

    private static final String PROMPT = "react.zh.v1";

    /** 最多 5 步。实测 2~3 步足够覆盖双跳问题，5 步是给"检索失败后换词重试"留余量 */
    private static final int MAX_STEPS = 5;

    /**
     * 单步 LLM 超时。云端 DeepSeek 正常 2~4s，30s 已很宽松；
     * 但换成内网 7B 后单步要 40~90s，写死 30s 会让 Agent 链路直接超时，故改为可配。
     */
    private final Duration llmTimeout;

    /** 单次工具超时。检索是本地计算，15s 还没回来基本是外部服务挂了 */
    private static final Duration TOOL_TIMEOUT = Duration.ofSeconds(15);

    /** 喂回模型的观察文本上限：太长会挤掉后面的步骤，也会诱导模型抄原文 */
    private static final int OBS_MAX = 900;

    /** 推给前端的观察文本上限：面板要能一眼看完 */
    private static final int OBS_UI_MAX = 320;

    /**
     * 引用上限。这里必须大于"单次请求可能产生的编号总数"，否则答案里会出现指向不存在的 [7]。
     * 3 次检索 × 每次 4 片 = 12，正好覆盖最大步数下的最坏情况；
     * 编号按首次命中顺序分配，所以列表位置就是编号，前端不需要再做映射。
     */
    private static final int MAX_CITATIONS = 12;

    private final ChatClient chatClient;
    private final PromptRegistry prompts;
    private final ConversationStore conversations;
    private final TraceWriter traces;
    private final ObjectMapper om;

    /** 工具注册表：name -> tool。白名单就是这个 Map 的 keySet */
    private final Map<String, AgentTool> tools = new LinkedHashMap<>();

    /**
     * 虚拟线程执行器：Agent 是阻塞式循环（等 LLM、等工具），用虚拟线程比占平台线程池便宜。
     * JDK 21 上这是最合适的用法——正好也是知识库里第 4 片讲的场景。
     */
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public ReActAgent(ChatClient chatClient, PromptRegistry prompts, ConversationStore conversations,
                      TraceWriter traces, ObjectMapper om, List<AgentTool> toolBeans,
                      @Value("${app.agent.llm-timeout-seconds:30}") int llmTimeoutSeconds) {
        this.chatClient = chatClient;
        this.llmTimeout = Duration.ofSeconds(llmTimeoutSeconds);
        this.prompts = prompts;
        this.conversations = conversations;
        this.traces = traces;
        this.om = om;
        toolBeans.forEach(t -> this.tools.put(t.name(), t));
        log.info("agent tools registered: {}", this.tools.keySet());
    }

    /**
     * 同步跑一次，给评测用。
     * 复用同一个 run()，只是把 SSE 事件收进内存：这样"线上看到的行为"和"评测量到的行为"是同一份代码，
     * 不会出现"评测很准、线上很飘"的经典问题。
     */
    public record Solved(String answer, List<Citation> citations, int steps, long ms) {
    }

    public Solved solve(String question) {
        Sinks.Many<ServerSentEvent<String>> sink = Sinks.many().unicast().onBackpressureBuffer();
        StringBuilder ans = new StringBuilder();
        List<Citation> cites = new ArrayList<>();
        int[] steps = {0};

        // 先订阅再跑：unicast 只在有订阅者时同步投递，run() 内部是阻塞循环
        sink.asFlux().subscribe(e -> {
            String ev = e.event();
            if ("token".equals(ev)) {
                ans.append(e.data());
            } else if ("citations".equals(ev)) {
                try {
                    JsonNode n = om.readTree(e.data());
                    cites.addAll(List.of(om.convertValue(n.path("citations"), Citation[].class)));
                } catch (Exception ignore) {
                }
            } else if ("step".equals(ev)) {
                try {
                    if (om.readTree(e.data()).path("n").asInt(0) > 0) steps[0]++;
                } catch (Exception ignore) {
                }
            }
        });

        long t0 = System.currentTimeMillis();
        run(question, null, sink);
        return new Solved(ans.toString(), cites, steps[0], System.currentTimeMillis() - t0);
    }

    /** 给 /api/agent/tools 用：让前端和 curl 都能看到"这个 Agent 会什么" */
    public List<Map<String, String>> toolCatalog() {
        return tools.values().stream()
                .map(t -> Map.of("name", t.name(), "description", t.description(),
                        "inputExample", t.inputExample()))
                .toList();
    }

    /**
     * 跑一次完整的 ReAct。事件通过 sink 往外发，方法本身是阻塞的——
     * 调用方（controller）把它扔到虚拟线程里，接口立刻返回 Flux，才做得到真流式。
     */
    public void run(String question, String conversationId, Sinks.Many<ServerSentEvent<String>> sink) {
        run(question, conversationId, null, sink);
    }

    /**
     * 带知识库范围的重载。scope 为 null 表示全库（评测、老接口都走这个语义）。
     * 范围会被塞进 ToolContext，由每个工具自己落实——工具是唯一取数通道，
     * 只要它们都认 scope，"限定范围"才是真的生效，而不是只改了个标签。
     */
    public void run(String question, String conversationId, java.util.Set<String> scope,
                    Sinks.Many<ServerSentEvent<String>> sink) {
        Trace trace = new Trace(UUID.randomUUID().toString().substring(0, 8), conversationId, question);
        // 整个请求一份上下文：引用编号在这里统一分配，保证答案里的 [n] 和前端引用列表一一对应
        ToolContext ctx = new ToolContext(scope);
        StringBuilder transcript = new StringBuilder();
        String finalAnswer = null;
        int stepsUsed = 0;

        try {
            sink.tryEmitNext(event("step", om.writeValueAsString(Map.of(
                    "n", 0, "thought", "开始分析问题，准备选择工具", "action", "plan"))));

            for (int step = 1; step <= MAX_STEPS; step++) {
                stepsUsed = step;
                long t0 = System.currentTimeMillis();
                String raw = callLlm(question, conversationId, transcript.toString());
                JsonNode node = parse(raw);
                if (node == null) {
                    // 模型没按格式输出：不猜，直接把这段文本当答案。比抛错让用户看到 500 好
                    log.warn("agent step {} not json, fallback to raw answer: {}", step, abbreviate(raw, 120));
                    finalAnswer = raw;
                    trace.step("llm-fallback", null, "step=" + step);
                    break;
                }

                String thought = node.path("thought").asText("");
                String action = node.path("action").asText("").strip();

                if ("final".equals(action)) {
                    finalAnswer = node.path("answer").asText("").strip();
                    trace.step("plan" + step, "final", (System.currentTimeMillis() - t0) + "ms");
                    sink.tryEmitNext(event("step", om.writeValueAsString(Map.of(
                            "n", step, "thought", thought, "action", "final"))));
                    break;
                }

                // 工具白名单校验：模型编一个 search_web 出来，这里就挡住
                AgentTool tool = tools.get(action);
                sink.tryEmitNext(event("step", om.writeValueAsString(Map.of(
                        "n", step, "thought", thought, "action", action))));

                if (tool == null) {
                    String msg = "没有名为 " + action + " 的工具。可用工具：" + tools.keySet();
                    transcript.append("步骤").append(step).append("：调用了不存在的工具 ").append(action)
                            .append("\n观察：").append(msg).append("\n\n");
                    sink.tryEmitNext(event("observe", om.writeValueAsString(Map.of(
                            "n", step, "tool", action, "ok", false, "text", msg))));
                    trace.step("tool-miss", action, "unknown tool");
                    continue;
                }

                Map<String, Object> input = toMap(node.path("actionInput"));
                String obs;
                long tTool = System.currentTimeMillis();
                try {
                    obs = CompletableFuture
                            .supplyAsync(() -> {
                                try {
                                    return tool.execute(input, ctx);
                                } catch (Exception e) {
                                    throw new RuntimeException(e);
                                }
                            }, executor)
                            .get(TOOL_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
                } catch (Exception e) {
                    // 工具失败不终止循环：把错误当成观察结果交回模型，它通常能换个参数重试
                    obs = "工具执行失败：" + e.getMessage();
                }
                long toolMs = System.currentTimeMillis() - tTool;
                if (obs == null) obs = "";

                transcript.append("步骤").append(step).append("：").append(action)
                        .append('(').append(toJson(input)).append(")\n")
                        .append("观察：").append(abbreviate(obs, OBS_MAX)).append("\n\n");

                sink.tryEmitNext(event("observe", om.writeValueAsString(Map.of(
                        "n", step, "tool", action, "ok", true,
                        "text", abbreviate(obs, OBS_UI_MAX),
                        "ms", toolMs))));
                trace.step("tool:" + action, "step=" + step, toolMs + "ms, obs=" + obs.length() + "B");
            }

            if (finalAnswer == null || finalAnswer.isBlank()) {
                // 步数用完还没给答案：强制收口。再问一次"直接答"，而不是把 transcript 丢给用户
                finalAnswer = forceFinal(question, transcript.toString());
                trace.step("force-final", "max-steps", finalAnswer.length() + " chars");
            }

            List<Citation> citations = ctx.citations(MAX_CITATIONS);
            sink.tryEmitNext(event("citations", om.writeValueAsString(Map.of("citations", citations))));

            // 答案已经完整拿到了，这里切成小块推给前端只是为了让气泡有打字效果，
            // 不是为了省 token——真流式要接 .stream()，但那会把"多步思考"和"逐步输出"混在一起
            for (String piece : chunk(finalAnswer, 14)) {
                sink.tryEmitNext(event("token", piece));
                Thread.sleep(12);
            }

            sink.tryEmitNext(event("done", "{}"));
            conversations.appendTurn(conversationId, question, finalAnswer);
            trace.step("answer", "steps=" + stepsUsed + ", cites=" + ctx.size(), finalAnswer.length() + " chars");
            traces.write(trace);
        } catch (Exception e) {
            log.error("agent failed", e);
            sink.tryEmitNext(event("error", toJson(Map.of("message", "Agent 执行失败：" + e.getMessage()))));
            trace.step("error", null, e.getMessage());
            traces.write(trace);
        } finally {
            sink.tryEmitComplete();
        }
    }

    private String callLlm(String question, String conversationId, String transcript) throws Exception {
        String system = prompts.render(PROMPT, Map.of("question", question));
        StringBuilder user = new StringBuilder();

        List<ConversationStore.Msg> history = conversations.history(conversationId);
        if (!history.isEmpty()) {
            user.append("对话历史（仅供消解指代，事实仍需检索）：\n");
            history.stream().skip(Math.max(0, history.size() - 4))
                    .forEach(m -> user.append(m.role()).append("：")
                            .append(abbreviate(m.content(), 160)).append('\n'));
            user.append('\n');
        }
        user.append(transcript.isEmpty() ? "还没有执行任何步骤。" : "已执行的步骤：\n" + transcript);
        user.append("\n下一步只输出一个 JSON 对象。");

        String msg = user.toString();
        return CompletableFuture.supplyAsync(() -> chatClient.prompt()
                        .system(system)
                        .user(msg)
                        .call()
                        .content(),
                executor)
                .get(llmTimeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** 步数用尽时的兜底：让模型只看已有观察直接作答，不再允许调工具 */
    private String forceFinal(String question, String transcript) throws Exception {
        String sys = "你是一个严谨的知识库助手。根据下面已经检索到的内容回答用户问题，"
                + "只用这些内容，不要编造，不要提工具。分点作答，每点后用 [编号] 标注来源。";
        String user = "问题：" + question + "\n\n已检索到的内容：\n" + transcript + "\n请直接给出最终答案。";
        return CompletableFuture.supplyAsync(() -> chatClient.prompt().system(sys).user(user).call().content(),
                executor).get(llmTimeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** 剥掉 ```json 围栏、前后的解释性文字，只取第一个 { 到最后一个 } */
    private JsonNode parse(String raw) {
        if (raw == null) return null;
        String s = raw.strip();
        int a = s.indexOf('{');
        int b = s.lastIndexOf('}');
        if (a < 0 || b <= a) return null;
        try {
            return om.readTree(s.substring(a, b + 1));
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> toMap(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return Map.of();
        try {
            return om.convertValue(node, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static List<String> chunk(String s, int size) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < s.length(); i += size) out.add(s.substring(i, Math.min(s.length(), i + size)));
        return out;
    }

    private static String abbreviate(String s, int max) {
        if (s == null) return "";
        String t = s.replaceAll("\\s+", " ").strip();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }

    private String toJson(Object o) {
        try {
            return om.writeValueAsString(o);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static ServerSentEvent<String> event(String name, String data) {
        return ServerSentEvent.<String>builder().event(name).data(data).build();
    }
}