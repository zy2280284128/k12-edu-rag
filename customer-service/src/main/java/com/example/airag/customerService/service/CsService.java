package com.example.airag.customerService.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.example.airag.customerService.client.KnowledgeClient;
import com.example.airag.customerService.config.CsProperties;
import com.example.airag.customerService.entity.CsFeedback;
import com.example.airag.customerService.entity.CsTicket;
import com.example.airag.customerService.mapper.CsFeedbackMapper;
import com.example.airag.customerService.mapper.CsTicketMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 客服流程的唯一实现：欢迎话术、转人工、工单查询、满意度、统计。
 * <p>
 * 这里刻意不调大模型。问答由 chat-service 提供，本服务只做"服务流程"，
 * 这样即使模型密钥失效，客服页的欢迎、快捷问题、转人工、评价仍然完整可用——
 * 演示和排障时这一点非常关键：能立刻区分"模型挂了"还是"客服流程挂了"。
 */
@Service
public class CsService {

    private static final Logger log = LoggerFactory.getLogger(CsService.class);
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final CsTicketMapper tickets;
    private final CsFeedbackMapper feedbacks;
    private final KnowledgeClient knowledge;
    private final CsProperties props;

    public CsService(CsTicketMapper tickets, CsFeedbackMapper feedbacks,
                     KnowledgeClient knowledge, CsProperties props) {
        this.tickets = tickets;
        this.feedbacks = feedbacks;
        this.knowledge = knowledge;
        this.props = props;
    }

    // ---------------------------------------------------------------- 首屏

    /**
     * 页面首屏需要的全部配置：品牌、欢迎语、快捷问题、客服语料分类、在线状态。
     * 一次给全，避免前端进页面发四五个请求。
     */
    public Map<String, Object> bootstrap() {
        String categoryId = knowledge.categoryIdByName(props.getCategoryName());
        boolean online = onlineNow();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("brand", props.getBrand());
        body.put("agentName", props.getAgentName());
        body.put("agentMeta", "平均响应 30 秒 · 已服务学员 50 万+");
        body.put("online", online);
        body.put("serviceHours", props.getServiceStart() + "-" + props.getServiceEnd());
        body.put("welcome", List.of(
                "Hi，我是" + props.getAgentName() + " 👋",
                "可为您解答课程报名、选课试听、退费发票、学习进度与账号问题，所有建议均依据最新学务规则给出。"));
        body.put("welcomeChips", welcomeChips());
        body.put("services", services());
        body.put("faqTabs", List.of("全部", "报名缴费", "课程学习", "退费发票", "账号问题"));
        body.put("faq", faqList());
        body.put("courseCategories", courseCategories());
        body.put("trust", trust());
        body.put("promise", List.of(
                "学务问题 24 小时内响应，复杂问题专人跟进",
                "所有课程与退费规则公开透明，签前告知",
                "专属顾问全程跟踪学习进度与效果"));
        body.put("categoryId", categoryId);
        body.put("categoryName", props.getCategoryName());
        body.put("kb", knowledge.size());
        body.put("todayTickets", countToday());
        body.put("notice", "课程与收费以学员中心订单为准，本页答复依据现行学务规则。");
        return body;
    }

    /** 首屏欢迎语下面的四个入口，比左栏的八宫格更"先给最常问的" */
    private List<Map<String, String>> welcomeChips() {
        return List.of(
                chip("课程报名", "课程怎么报名？有优惠吗？"),
                chip("选课试听", "怎么预约免费试听课？"),
                chip("退费发票", "课程退款规则是什么？"),
                chip("学习进度", "我的学习进度怎么查看？"));
    }

    private Map<String, String> chip(String label, String q) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("label", label);
        m.put("q", q);
        return m;
    }

    /**
     * 左栏八宫格自助服务。
     * 每项自带一个问句，点了就直接发问——空跳到空白输入框等于没做。
     * icon 是语义 key，具体图形由前端 SVG 决定，后端不吐 HTML。
     */
    private List<Map<String, String>> services() {
        String[][] items = {
                {"enroll", "报名咨询", "课程怎么报名？支持哪些支付方式？"},
                {"course", "课程查询", "有哪些课程可以选择？"},
                {"trial", "试听预约", "怎么预约免费试听课？"},
                {"refund", "退费发票", "课程退款规则是什么？发票怎么开？"},
                {"progress", "学习进度", "我的学习进度怎么查看？"},
                {"account", "账号密码", "忘记登录密码怎么办？"},
                {"material", "学习资料", "学习资料在哪里下载？"},
                {"feedback", "投诉建议", "对课程或服务有建议怎么反馈？"}
        };
        List<Map<String, String>> list = new ArrayList<>();
        for (String[] it : items) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("icon", it[0]);
            m.put("label", it[1]);
            m.put("q", it[2]);
            list.add(m);
        }
        return list;
    }

    /**
     * 常见问题：扁平的"标签 + 问题"列表。
     * 之前是分组结构，但这个页面的右栏是页签筛选，扁平数据前端直接过滤更省事，
     * 也让"全部"这种视图不用再拆一遍。
     */
    private List<Map<String, Object>> faqList() {
        String[][] items = {
                {"报名缴费", "刚报完名，什么时候开课？", "1"},
                {"报名缴费", "课程怎么报名？支持哪些支付方式？", "0"},
                {"报名缴费", "有没有试听课？怎么预约？", "0"},
                {"报名缴费", "报价包含教材费和工具费吗？", "0"},
                {"课程学习", "缺课可以看回放吗？有效期多久？", "0"},
                {"课程学习", "学习进度在哪里查看？", "0"},
                {"课程学习", "如何更换班级或授课老师？", "0"},
                {"退费发票", "课程退款规则是什么？多久到账？", "0"},
                {"退费发票", "发票怎么开具？支持电子发票吗？", "0"},
                {"账号问题", "忘记登录密码怎么办？", "0"},
                {"账号问题", "可以换绑手机号吗？", "0"}
        };
        List<Map<String, Object>> list = new ArrayList<>();
        for (String[] it : items) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tag", it[0]);
            m.put("q", it[1]);
            m.put("isNew", "1".equals(it[2]));
            list.add(m);
        }
        return list;
    }

    /** 右栏课程分类：按大类给几个高频方向，点了带上具体问句 */
    private List<Map<String, Object>> courseCategories() {
        List<Map<String, Object>> list = new ArrayList<>();
        list.add(cat("职业技能", new String[][]{
                {"编程开发", "有哪些编程开发课程？"},
                {"产品运营", "产品运营课程怎么学？"},
                {"设计创意", "设计创意课程有哪些？"},
                {"财税会计", "财税会计课程怎么收费？"}}));
        list.add(cat("语言学习", new String[][]{
                {"英语", "英语课程有哪些班型？"},
                {"日语", "日语零基础怎么学？"},
                {"韩语", "韩语课程适合入门吗？"}}));
        list.add(cat("青少素养", new String[][]{
                {"少儿编程", "少儿编程怎么分班？"},
                {"科学实验", "科学实验课适合几岁？"},
                {"美术书法", "美术书法课程有哪些？"}}));
        list.add(cat("学历提升", new String[][]{
                {"专升本", "专升本课程怎么安排？"},
                {"考研辅导", "考研辅导怎么报名？"}}));
        return list;
    }

    private Map<String, Object> cat(String name, String[][] items) {
        List<Map<String, String>> subs = new ArrayList<>();
        for (String[] it : items) subs.add(chip(it[0], it[1]));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("items", subs);
        return m;
    }

    /** 中栏顶部的信任背书：机构自报的口径，纯展示，不进知识库 */
    private List<Map<String, String>> trust() {
        String[][] items = {
                {"50", "万+", "累计服务学员"},
                {"2000", "位", "认证讲师团队"},
                {"300", "座", "覆盖城市"},
                {"98", "%", "学员好评率"}
        };
        List<Map<String, String>> list = new ArrayList<>();
        for (String[] it : items) {
            Map<String, String> m = new LinkedHashMap<>();
            m.put("num", it[0]);
            m.put("unit", it[1]);
            m.put("label", it[2]);
            list.add(m);
        }
        return list;
    }

    // ---------------------------------------------------------------- 转人工

    public record TransferRequest(String conversationId, String topic, String phone, String detail) {
    }

    public Map<String, Object> transfer(TransferRequest req) {
        if (req == null || req.detail() == null || req.detail().trim().length() < 5) {
            throw new IllegalArgumentException("请把问题描述清楚一些（至少 5 个字），人工客服才好接手");
        }
        String phone = req.phone() == null ? null : req.phone().replaceAll("[^0-9*]", "");
        if (phone != null && !phone.isEmpty() && !phone.matches("^1[3-9]\\d{9}$|^1[3-9]\\d\\*{4}\\d{4}$")) {
            throw new IllegalArgumentException("手机号格式不正确");
        }

        boolean online = onlineNow();
        int today = countToday();
        CsTicket saved = null;

        /* 工单号用"当日计数 +1"生成，并发下会撞唯一键。
           这里不引数据库序列：客服量级（一个演示/小团队）根本没到需要序列的程度，
           撞了就 +1 重试，最多 5 次；真到了高并发再换成 sequence，成本一样低。 */
        for (int i = 0; i < 5 && saved == null; i++) {
            String no = props.getTicketPrefix() + LocalDate.now().format(DAY)
                    + String.format("%06d", today + 1 + i);
            CsTicket t = CsTicket.builder()
                    .ticketNo(no)
                    .conversationId(req.conversationId())
                    .topic(req.topic() == null || req.topic().isBlank() ? "其他" : req.topic().trim())
                    .phone(phone)
                    .detail(req.detail().trim())
                    .queueNo(today + 1 + i)
                    .status(online ? "WAITING" : "OFFLINE")
                    .createdAt(Instant.now())
                    .build();
            try {
                tickets.insert(t);
                saved = t;
            } catch (DuplicateKeyException e) {
                log.warn("工单号 {} 已存在，重试", no);
            }
        }
        if (saved == null) {
            throw new IllegalStateException("工单创建失败，请稍后重试或直接联系学务顾问");
        }

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ticketNo", saved.getTicketNo());
        res.put("queueNo", saved.getQueueNo());
        res.put("waitMinutes", online ? Math.max(saved.getQueueNo() * 2, 2) : 0);
        res.put("online", online);
        res.put("status", saved.getStatus());
        res.put("message", online
                ? "已为您转接人工客服，当前排在第 " + saved.getQueueNo() + " 位，预计等待 "
                  + Math.max(saved.getQueueNo() * 2, 2) + " 分钟。工单号 " + saved.getTicketNo() + "，可凭此号查询进度。"
                : "当前非人工服务时间（" + props.getServiceStart() + "-" + props.getServiceEnd()
                  + "），已为您登记工单 " + saved.getTicketNo() + "，人工客服将在次日 10:00 前回电。");
        return res;
    }

    public Map<String, Object> tickets(String conversationId) {
        if (conversationId == null || conversationId.isBlank()) {
            throw new IllegalArgumentException("缺少 conversationId");
        }
        LambdaQueryWrapper<CsTicket> q = Wrappers.<CsTicket>lambdaQuery()
                .eq(CsTicket::getConversationId, conversationId)
                .orderByDesc(CsTicket::getId)
                .last("limit 10");
        List<CsTicket> list = tickets.selectList(q);
        List<Map<String, Object>> items = list.stream().map(t -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ticketNo", t.getTicketNo());
            m.put("topic", t.getTopic());
            m.put("status", t.getStatus());
            m.put("queueNo", t.getQueueNo());
            m.put("createdAt", t.getCreatedAt());
            return m;
        }).toList();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("conversationId", conversationId);
        body.put("count", items.size());
        body.put("tickets", items);
        return body;
    }

    // ---------------------------------------------------------------- 坐席

    /**
     * 全量工单（坐席视角）。可按 status 过滤，分页。
     * <p>
     * 这是"我的工单"之外的另一个口子：那边只给同一个会话的 10 条，客服看不到别人的排队。
     */
    public Map<String, Object> allTickets(String status, int page, int size) {
        int p = Math.max(page, 1);
        int s = Math.min(Math.max(size, 1), 100);
        // 条件与排序分开：PG 下 SELECT COUNT(*) ... ORDER BY id 会报 "column must appear in GROUP BY"
        LambdaQueryWrapper<CsTicket> q = Wrappers.<CsTicket>lambdaQuery();
        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            q.eq(CsTicket::getStatus, status.toUpperCase());
        }
        long total = tickets.selectCount(q);
        List<CsTicket> list = tickets.selectList(q.orderByDesc(CsTicket::getId)
                .last("limit " + s + " offset " + (long) (p - 1) * s));
        List<Map<String, Object>> items = list.stream().map(t -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ticketNo", t.getTicketNo());
            m.put("conversationId", t.getConversationId());
            m.put("topic", t.getTopic());
            m.put("phone", maskPhone(t.getPhone()));
            m.put("detail", t.getDetail());
            m.put("queueNo", t.getQueueNo());
            m.put("status", t.getStatus());
            m.put("createdAt", t.getCreatedAt());
            return m;
        }).toList();

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("page", p);
        body.put("size", s);
        body.put("total", total);
        body.put("pages", (total + s - 1) / s);
        body.put("tickets", items);
        return body;
    }

    /** 客户联系方式在坐席列表里只露中间四位，要看全的走客户档案接口 */
    private static String maskPhone(String phone) {
        if (phone == null || phone.length() < 8) return phone;
        return phone.substring(0, 3) + "****" + phone.substring(phone.length() - 4);
    }

    /** 坐席流转工单状态：WAITING/OFFLINE → HANDLING → RESOLVED/CLOSED，也允许重新打回 WAITING */
    public Map<String, Object> updateTicketStatus(String ticketNo, String status) {
        if (ticketNo == null || ticketNo.isBlank()) {
            throw new IllegalArgumentException("缺少工单号");
        }
        String target = status == null ? "" : status.trim().toUpperCase();
        if (!Set.of("WAITING", "HANDLING", "RESOLVED", "CLOSED").contains(target)) {
            throw new IllegalArgumentException("status 只能是 WAITING / HANDLING / RESOLVED / CLOSED");
        }
        CsTicket t = tickets.selectOne(Wrappers.<CsTicket>lambdaQuery()
                .eq(CsTicket::getTicketNo, ticketNo).last("limit 1"));
        if (t == null) {
            throw new IllegalArgumentException("工单不存在：" + ticketNo);
        }
        t.setStatus(target);
        tickets.updateById(t);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("ticketNo", ticketNo);
        body.put("status", target);
        return body;
    }

    // ---------------------------------------------------------------- 满意度

    public record FeedbackRequest(String conversationId, Integer score, List<String> tags, String comment) {
    }

    public Map<String, Object> feedback(FeedbackRequest req) {
        if (req == null || req.score() == null || req.score() < 1 || req.score() > 5) {
            throw new IllegalArgumentException("评分需在 1—5 之间");
        }
        String tags = req.tags() == null ? null : String.join(",", req.tags());
        CsFeedback f = CsFeedback.builder()
                .conversationId(req.conversationId())
                .score(req.score())
                .tags(tags)
                .comment(req.comment())
                .createdAt(Instant.now())
                .build();
        feedbacks.insert(f);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", true);
        res.put("score", f.getScore());
        res.put("message", switch (f.getScore()) {
            case 5 -> "感谢您的五星好评，我们会继续努力。";
            case 4 -> "感谢评价，还有哪里可以做得更好，欢迎留言告诉我们。";
            case 3 -> "已记录，我们会针对这个问题做改进。";
            default -> "很抱歉没有帮到您，已记录并会安排人工复核。";
        });
        res.put("avgScore", avgScore());
        return res;
    }

    // ---------------------------------------------------------------- 统计

    public Map<String, Object> stats() {
        List<CsFeedback> all = feedbacks.selectList(Wrappers.emptyWrapper());
        int[] dist = new int[6];
        double sum = 0;
        for (CsFeedback f : all) {
            int s = f.getScore() == null ? 0 : f.getScore();
            if (s >= 1 && s <= 5) {
                dist[s]++;
                sum += s;
            }
        }
        Map<String, Integer> distribution = new LinkedHashMap<>();
        for (int i = 5; i >= 1; i--) {
            distribution.put(i + "星", dist[i]);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("totalTickets", tickets.selectCount(Wrappers.emptyWrapper()));
        body.put("todayTickets", countToday());
        body.put("waitingTickets", tickets.selectCount(
                Wrappers.<CsTicket>lambdaQuery().eq(CsTicket::getStatus, "WAITING")));
        body.put("feedbackCount", all.size());
        body.put("avgScore", all.isEmpty() ? null : Math.round(sum / all.size() * 100) / 100.0);
        body.put("scoreDistribution", distribution);
        body.put("knowledgeReachable", knowledge.ping());
        return body;
    }

    // ---------------------------------------------------------------- 内部

    private boolean onlineNow() {
        try {
            LocalTime now = LocalTime.now();
            LocalTime start = LocalTime.parse(props.getServiceStart(), HHMM);
            LocalTime end = LocalTime.parse(props.getServiceEnd(), HHMM);
            return !now.isBefore(start) && !now.isAfter(end);
        } catch (Exception e) {
            return true;
        }
    }

    private int countToday() {
        Instant start = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant();
        return Math.toIntExact(tickets.selectCount(
                Wrappers.<CsTicket>lambdaQuery().ge(CsTicket::getCreatedAt, start)));
    }

    private Double avgScore() {
        List<CsFeedback> all = feedbacks.selectList(Wrappers.emptyWrapper());
        if (all.isEmpty()) return null;
        double sum = all.stream().mapToInt(f -> f.getScore() == null ? 0 : f.getScore()).sum();
        return Math.round(sum / all.size() * 100) / 100.0;
    }
}