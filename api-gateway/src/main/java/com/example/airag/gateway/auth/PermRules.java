package com.example.airag.gateway.auth;

import org.springframework.http.HttpMethod;

import java.util.List;

/**
 * 路径 → 权限点 的映射表。
 * <p>
 * 为什么放在网关而不是每个服务里加注解：这是同一份策略。
 * 放在 5 个服务里就是 5 份，改一处漏四处；放在网关，权限的"总账"只有一张表，
 * 出了问题也只在一个地方查。代价是网关必须知道接口语义，所以规则要写得窄而明确。
 */
public final class PermRules {

    private PermRules() {
    }

    /** rule: 方法（null=任意）+ 路径前缀 + 需要的权限点（null=登录即可） */
    public record Rule(HttpMethod method, String pathPrefix, String perm) {
        boolean matches(HttpMethod m, String path) {
            if (method != null && !method.equals(m)) return false;
            return path.equals(pathPrefix) || path.startsWith(pathPrefix.endsWith("/") ? pathPrefix : pathPrefix + "/")
                    || path.startsWith(pathPrefix);
        }
    }

    /** 顺序敏感：先长后短，第一次命中即生效 */
    public static final List<Rule> RULES = List.of(
            // ---------- 账号域自身 ----------
            // 导出比列表更敏感，必须排在 /api/auth/admin/audit 之前（matches 是前缀匹配）
            new Rule(HttpMethod.GET, "/api/auth/admin/audit/export", "admin:audit:read"),
            new Rule(HttpMethod.GET, "/api/auth/admin/audit", "admin:audit:read"),
            new Rule(HttpMethod.GET, "/api/auth/admin/login-logs", "admin:audit:read"),
            new Rule(HttpMethod.GET, "/api/auth/admin/users", "admin:user:read"),
            new Rule(null, "/api/auth/admin/users", "admin:user:write"),
            new Rule(HttpMethod.GET, "/api/auth/admin/roles", "admin:role:read"),
            new Rule(null, "/api/auth/admin/roles", "admin:role:write"),
            new Rule(null, "/api/auth/me", null),
            new Rule(null, "/api/auth/password", null),

            // ---------- 问答 ----------
            new Rule(HttpMethod.POST, "/api/chat/cache/warm", "chat:cache:warm"),
            new Rule(HttpMethod.DELETE, "/api/chat/cache", "chat:cache:clear"),
            new Rule(null, "/api/chat", "chat:ask"),
            new Rule(null, "/api/agent", "chat:agent:use"),
            new Rule(null, "/api/prompt", "chat:ask"),
            new Rule(null, "/api/trace", "chat:ask"),

            // ---------- 评测 ----------
            new Rule(HttpMethod.GET, "/api/eval", "eval:read"),
            new Rule(null, "/api/eval", "eval:run"),

            // ---------- 知识库 ----------
            new Rule(HttpMethod.GET, "/api/kb", "kb:doc:read"),
            new Rule(null, "/api/kb/categories", "kb:category:manage"),
            new Rule(null, "/api/kb/upload", "kb:doc:write"),
            new Rule(null, "/api/kb/clear", "kb:doc:write"),
            // 运行期开关和权重是"改检索行为"，不是查文档，读到 write 这一档
            new Rule(HttpMethod.POST, "/api/kb/flags", "kb:doc:write"),
            new Rule(null, "/api/kb/bm25-weight", "kb:doc:write"),
            new Rule(HttpMethod.DELETE, "/api/kb", "kb:doc:write"),
            new Rule(null, "/api/kb", "kb:doc:read"),

            // ---------- 客服 ----------
            // 全量工单/坐席流转是内部能力，必须排在 /api/cs/tickets 之前
            new Rule(null, "/api/cs/tickets/all", "cs:ticket:handle"),
            new Rule(null, "/api/cs/tickets/", "cs:ticket:handle"),
            // 查"自己这次会话的工单"是访客的正当需求（转人工之后要能看见进度），
            // 只按 conversationId 取，不列全量，所以登录即可；全量工单和统计才要权限点
            new Rule(HttpMethod.GET, "/api/cs/tickets", null),
            new Rule(null, "/api/cs/tickets", "cs:ticket:handle"),
            new Rule(null, "/api/cs/stats", "cs:stats"),
            new Rule(null, "/api/cs/quality", "cs:stats"),
            new Rule(null, "/api/cs/transfer", "cs:transfer")
    );

    /**
     * @return 需要的权限点；null 表示"登录即可"，无需权限点
     */
    public static String required(HttpMethod method, String path) {
        for (Rule r : RULES) {
            if (r.matches(method, path)) return r.perm();
        }
        // /api/cs/** 其余接口（会话、档案、满意度）登录即可；
        // 未列出的 /api/** 一律"登录即可"而不是"放行"——漏配规则时宁可少给权限
        return null;
    }

    /**
     * 页面 → 菜单权限点。
     * <p>
     * 为什么要单独一张表：接口层的权限点管的是"能不能调这个 API"，
     * 页面能打开、接口全 403 的体验比 404 更糟——用户会以为系统坏了。
     * 所以页面也按菜单权限点拦一道，拦不住才回退到"没权限就直接不给看"。
     */
    private static final java.util.Map<String, String> PAGE_PERMS = new java.util.LinkedHashMap<>();

    /** 按"重要程度"排的兜底顺序：被拦时跳到第一个有权限的页面 */
    private static final java.util.List<String[]> PAGE_ORDER = java.util.List.of(
            new String[]{"menu:chat", "/chat.html"},
            new String[]{"menu:cs", "/cs.html"},
            new String[]{"menu:console", "/index.html"},
            new String[]{"menu:kb", "/knowledge.html"},
            new String[]{"menu:eval", "/ops.html"}
    );

    static {
        PAGE_PERMS.put("/index.html", "menu:console");
        PAGE_PERMS.put("/chat.html", "menu:chat");
        PAGE_PERMS.put("/cs.html", "menu:cs");
        PAGE_PERMS.put("/cs-agent.html", "cs:ticket:handle");
        PAGE_PERMS.put("/knowledge.html", "menu:kb");
        PAGE_PERMS.put("/upload.html", "menu:kb");
        PAGE_PERMS.put("/ops.html", "menu:eval");
        PAGE_PERMS.put("/admin/users.html", "admin:user:read");
        PAGE_PERMS.put("/admin/roles.html", "admin:role:read");
        PAGE_PERMS.put("/admin/audit.html", "admin:audit:read");
    }

    /**
     * @return 打开这个页面需要的权限点；null 表示登录即可
     */
    public static String pagePerm(String path) {
        String p = "/".equals(path) ? "/index.html" : path;
        return PAGE_PERMS.get(p);
    }

    /**
     * 被拦时往哪跳：第一个他有权限的页面；一个都没有返回 null（调用方给 403）。
     */
    public static String fallbackPage(java.util.Collection<String> perms, boolean isAdmin) {
        if (isAdmin) return "/index.html";
        for (String[] kv : PAGE_ORDER) {
            if (perms != null && perms.contains(kv[0])) return kv[1];
        }
        return null;
    }

    /** 公开接口：不需要 token */
    public static boolean isPublic(String path) {
        // logout 不算公开：它是写操作，必须带会话 + CSRF 头，否则任何页面都能把访客强制登出
        return path.equals("/api/auth/login")
                || path.equals("/api/auth/refresh")
                || path.equals("/api/auth/bootstrap");
    }

    /** 静态资源放行：没有它们，登录页自己都加载不出来 */
    public static boolean isStatic(String path) {
        return path.startsWith("/css/") || path.startsWith("/js/") || path.startsWith("/img/")
                || path.equals("/favicon.svg") || path.equals("/favicon.ico");
    }

    /** 需要登录才可访问的页面 */
    public static boolean isProtectedPage(String path) {
        if (path.equals("/")) return true;
        if (path.equals("/login.html")) return false;
        return path.endsWith(".html");
    }
}