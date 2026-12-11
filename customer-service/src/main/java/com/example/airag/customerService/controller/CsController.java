package com.example.airag.customerService.controller;

import com.example.airag.customerService.service.ChatLogService;
import com.example.airag.customerService.service.CsService;
import com.example.airag.customerService.service.HealthService;
import com.example.airag.customerService.service.ProfileService;
import com.example.airag.customerService.service.SessionStore;
import com.example.airag.customerService.service.StudentService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 客服对外接口。网关把 /api/cs/** 转到这里。
 * <p>
 * 唯一没有在这里的接口是"提问"：客服页的问答直接打 chat-service 的 /api/chat/stream，
 * 只多传一个 categoryId 把范围收敛到客服语料。不在这里再包一层的原因——
 * 包一层就多一次流转、多一处超时、多一份 SSE 解析，收益是"路径看起来统一"，
 * 代价是排障时永远说不清断在哪一段。
 * <p>
 * 但"问完之后"的三件事必须落库/进缓存，所以有 /turn：前端拿到完整回答后回调一次，
 * 把这一轮写进 Redis（会话）和 PG（问答日志）。这样问答链路与服务闭环各自独立——
 * Redis 挂了，答案照样出来了，只是历史会话变空。
 */
@RestController
@RequestMapping("/api/cs")
public class CsController {

    private final CsService cs;
    private final ProfileService profiles;
    private final StudentService students;
    private final SessionStore sessions;
    private final ChatLogService chatLogs;
    private final HealthService health;

    public CsController(CsService cs, ProfileService profiles, StudentService students,
                        SessionStore sessions, ChatLogService chatLogs, HealthService health) {
        this.cs = cs;
        this.profiles = profiles;
        this.students = students;
        this.sessions = sessions;
        this.chatLogs = chatLogs;
        this.health = health;
    }

    /** 首屏：品牌、欢迎语、快捷问题、FAQ 分组、客服语料分类、在线状态、知识库规模 */
    @GetMapping("/bootstrap")
    public Map<String, Object> bootstrap() {
        return cs.bootstrap();
    }

    /** 客户档案（MySQL）：套餐、合约、近 3 期账单、账单变多的原因 */
    @GetMapping("/profile")
    public Map<String, Object> profile(@RequestParam String phone) {
        return profiles.profile(phone);
    }

    /** 学员档案（MySQL edu_*）：学员号/手机号查剩余课时、在学课程、最近缴费 */
    @GetMapping("/student")
    public Map<String, Object> student(@RequestParam String keyword) {
        return students.find(keyword);
    }
    /** 转人工：落工单（PG），返回工单号 + 排队号 */
    @PostMapping("/transfer")
    public Map<String, Object> transfer(@RequestBody CsService.TransferRequest req) {
        return cs.transfer(req);
    }

    /** 我的工单（按会话查最近 10 条） */
    @GetMapping("/tickets")
    public Map<String, Object> tickets(@RequestParam String conversationId) {
        return cs.tickets(conversationId);
    }

    /** 全量工单（坐席）：分页 + 状态过滤，需 cs:ticket:handle */
    @GetMapping("/tickets/all")
    public Map<String, Object> allTickets(@RequestParam(required = false) String status,
                                          @RequestParam(defaultValue = "1") int page,
                                          @RequestParam(defaultValue = "20") int size) {
        return cs.allTickets(status, page, size);
    }

    /** 未关闭工单的答复：目前只有"已回电/已解决"两种流转 */
    @PostMapping("/tickets/{ticketNo}/status")
    public Map<String, Object> updateTicket(@PathVariable String ticketNo, @RequestBody Map<String, String> body) {
        return cs.updateTicketStatus(ticketNo, body == null ? null : body.get("status"));
    }

    /** 会话满意度：1—5 星 + 标签 + 文字 */
    @PostMapping("/feedback")
    public Map<String, Object> feedback(@RequestBody CsService.FeedbackRequest req) {
        return cs.feedback(req);
    }

    /** 服务统计：工单量、排队数、满意度均值与分布 */
    @GetMapping("/stats")
    public Map<String, Object> stats() {
        return cs.stats();
    }

    // ---------------------------------------------------------------- 会话（Redis）

    public record TurnRequest(String conversationId, String question, String answer,
                              List<String> citations, Boolean fallback, Long latencyMs) {
    }

    /** 一轮问答结束后的回写：Redis 存正文，PG 存统计骨头 */
    @PostMapping("/turn")
    public Map<String, Object> turn(@RequestBody TurnRequest req) {
        if (req == null || req.conversationId() == null || req.question() == null) {
            throw new IllegalArgumentException("缺少 conversationId 或 question");
        }
        List<String> cites = req.citations() == null ? List.of() : req.citations();
        boolean fallback = Boolean.TRUE.equals(req.fallback());
        long latency = req.latencyMs() == null ? 0 : req.latencyMs();

        sessions.appendTurn(req.conversationId(), req.question(), req.answer(),
                cites, fallback, latency);
        chatLogs.record(req.conversationId(), req.question(), req.answer(),
                cites.size(), fallback, latency);
        return Map.of("ok", true);
    }

    /** 会话列表（Redis，最近 N 条） */
    @GetMapping("/sessions")
    public Map<String, Object> sessions(@RequestParam(defaultValue = "20") int limit) {
        return Map.of("sessions", sessions.list(limit));
    }

    /** 单个会话的完整转写 */
    @GetMapping("/sessions/{id}")
    public Map<String, Object> session(@PathVariable String id) {
        return sessions.get(id);
    }

    /** 重命名会话 */
    @PostMapping("/sessions/{id}/title")
    public Map<String, Object> rename(@PathVariable String id, @RequestBody Map<String, String> body) {
        return Map.of("ok", sessions.rename(id, body.get("title")));
    }

    /** 删除会话（只删 Redis 里的会话与消息，工单和评价不动） */
    @DeleteMapping("/sessions/{id}")
    public Map<String, Object> deleteSession(@PathVariable String id) {
        return Map.of("ok", sessions.delete(id));
    }

    // ---------------------------------------------------------------- 健康

    /** 就绪探针（启动脚本用）：不查库也能返回，库挂了会 500，正好能当健康信号 */
    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "UP", "service", "customer-service");
    }

    /** 三库连通性：postgres / mysql / redis */
    @GetMapping("/health3")
    public Map<String, Object> health3() {
        return health.check();
    }

    /** 近 N 天问答质量（PG 视图）：轮数、兜底率、平均引用数、平均耗时 */
    @GetMapping("/quality")
    public Map<String, Object> quality(@RequestParam(defaultValue = "7") int days) {
        return Map.of("days", days, "rows", chatLogs.quality(days));
    }
}