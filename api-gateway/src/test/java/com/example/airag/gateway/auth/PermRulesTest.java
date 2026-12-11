package com.example.airag.gateway.auth;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 权限总账的护栏测试。
 * <p>
 * 这张表是"前缀匹配 + 顺序敏感"的，最容易犯的错有两类：
 * 1) 长前缀被短前缀抢先命中（/api/auth/admin/audit/export 被 /api/auth/admin/audit 吃掉）；
 * 2) 方法维度漏判（GET 该只读，却被"任意方法"的规则拿去要写权限）。
 * 所以断言不测实现细节，只测"某个真实请求落到哪个权限点"。
 */
class PermRulesTest {

    @Test
    @DisplayName("审计导出不能落回总表权限：导出单独一枚权限点，顺序必须在前")
    void auditExportPrecedesAuditList() {
        assertEquals("admin:audit:read", PermRules.required(HttpMethod.GET, "/api/auth/admin/audit/export"));
        assertEquals("admin:audit:read", PermRules.required(HttpMethod.GET, "/api/auth/admin/audit"));
        assertEquals("admin:audit:read", PermRules.required(HttpMethod.GET, "/api/auth/admin/audit?page=2&size=20"));
        assertEquals("admin:audit:read", PermRules.required(HttpMethod.GET, "/api/auth/admin/login-logs"));
    }

    @Test
    @DisplayName("账号管理：读接口只读权限，写操作要写权限")
    void userAdminSplitByMethod() {
        assertEquals("admin:user:read", PermRules.required(HttpMethod.GET, "/api/auth/admin/users"));
        assertEquals("admin:user:write", PermRules.required(HttpMethod.POST, "/api/auth/admin/users"));
        assertEquals("admin:user:write", PermRules.required(HttpMethod.DELETE, "/api/auth/admin/users/3"));
        assertEquals("admin:role:read", PermRules.required(HttpMethod.GET, "/api/auth/admin/roles"));
        assertEquals("admin:role:write", PermRules.required(HttpMethod.PUT, "/api/auth/admin/roles/4"));
    }

    @Test
    @DisplayName("自助接口只要求登录：/api/auth/me 与改密不需要额外权限点")
    void selfServiceNeedsLoginOnly() {
        assertNull(PermRules.required(HttpMethod.GET, "/api/auth/me"));
        assertNull(PermRules.required(HttpMethod.POST, "/api/auth/password"));
        assertTrue(PermRules.isPublic("/api/auth/login"));
        assertTrue(PermRules.isPublic("/api/auth/refresh"));
        // 登出是写操作，必须带 token + CSRF，不能算公开
        assertFalse(PermRules.isPublic("/api/auth/logout"));
    }

    @Test
    @DisplayName("客服：全量工单与坐席流转要 cs:ticket:handle，查自己的工单只要登录")
    void csTicketRules() {
        assertEquals("cs:ticket:handle", PermRules.required(HttpMethod.GET, "/api/cs/tickets/all"));
        assertEquals("cs:ticket:handle", PermRules.required(HttpMethod.POST, "/api/cs/tickets/QH20261210000001/status"));
        assertNull(PermRules.required(HttpMethod.GET, "/api/cs/tickets?conversationId=abc"));
        // 不带 conversationId 的 GET 也是"登录即可"：控制器把它当必填参数，缺参直接 400，
        // 拿到值也只返回这一通会话的工单，不构成全量列举；全量走 /tickets/all
        assertNull(PermRules.required(HttpMethod.GET, "/api/cs/tickets"));
        assertEquals("cs:stats", PermRules.required(HttpMethod.GET, "/api/cs/stats"));
        assertEquals("cs:stats", PermRules.required(HttpMethod.GET, "/api/cs/quality?days=7"));
    }

    @Test
    @DisplayName("知识库：改检索行为的开关与权重算写权限，读文档算读权限")
    void kbWriteVsRead() {
        assertEquals("kb:doc:write", PermRules.required(HttpMethod.POST, "/api/kb/flags"));
        assertEquals("kb:doc:write", PermRules.required(HttpMethod.POST, "/api/kb/bm25-weight?w=1.2"));
        assertEquals("kb:doc:write", PermRules.required(HttpMethod.POST, "/api/kb/upload-sync"));
        assertEquals("kb:doc:write", PermRules.required(HttpMethod.POST, "/api/kb/clear"));
        assertEquals("kb:doc:write", PermRules.required(HttpMethod.DELETE, "/api/kb/documents/01-%E6%8A%A5%E5%90%8D.md"));
        assertEquals("kb:doc:read", PermRules.required(HttpMethod.GET, "/api/kb/stats"));
        assertEquals("kb:doc:read", PermRules.required(HttpMethod.GET, "/api/kb/documents"));
        // 分类的增删改是管理动作，不能用读权限混过去
        assertEquals("kb:category:manage", PermRules.required(HttpMethod.POST, "/api/kb/categories"));
    }

    @Test
    @DisplayName("问答缓存：预热与清空分属两枚权限点，普通提问只要 chat:ask")
    void chatCacheRules() {
        assertEquals("chat:cache:warm", PermRules.required(HttpMethod.POST, "/api/chat/cache/warm"));
        assertEquals("chat:cache:clear", PermRules.required(HttpMethod.DELETE, "/api/chat/cache"));
        assertEquals("chat:ask", PermRules.required(HttpMethod.GET, "/api/chat/cache/stats"));
        assertEquals("chat:ask", PermRules.required(HttpMethod.POST, "/api/chat/stream"));
        assertEquals("chat:ask", PermRules.required(HttpMethod.POST, "/api/chat/feedback"));
    }

    @Test
    @DisplayName("未登记的接口回落到\"登录即可\"，不会误放行成匿名")
    void unknownApiFallsBackToLoginOnly() {
        // 客服域里没有单独规则的会话/档案接口：登录即可，但不等于匿名
        assertNull(PermRules.required(HttpMethod.GET, "/api/cs/session/abc"));
        assertNull(PermRules.required(HttpMethod.POST, "/api/cs/satisfaction"));
        // 有规则的接口仍按规则走，别指望"没配就等于放开"
        assertEquals("kb:doc:read", PermRules.required(HttpMethod.GET, "/api/kb/debug/retrieve?q=退款"));
        assertEquals("chat:ask", PermRules.required(HttpMethod.GET, "/api/trace/recent"));
    }

    @Test
    @DisplayName("页面权限：坐席台跟接口同权限点，运维台要 menu:eval")
    void pagePerms() {
        assertEquals("menu:console", PermRules.pagePerm("/index.html"));
        assertEquals("menu:console", PermRules.pagePerm("/"));
        assertEquals("menu:chat", PermRules.pagePerm("/chat.html"));
        assertEquals("cs:ticket:handle", PermRules.pagePerm("/cs-agent.html"));
        assertEquals("admin:audit:read", PermRules.pagePerm("/admin/audit.html"));
        assertEquals("menu:eval", PermRules.pagePerm("/ops.html"));
        assertNull(PermRules.pagePerm("/login.html"));
    }

    @Test
    @DisplayName("被拦后的落点：按 chat → cs → console 的顺序找第一个有权限的页面")
    void fallbackPicksFirstAllowedPage() {
        assertEquals("/chat.html", PermRules.fallbackPage(List.of("menu:chat", "menu:kb"), false));
        assertEquals("/cs.html", PermRules.fallbackPage(List.of("menu:cs"), false));
        assertEquals("/ops.html", PermRules.fallbackPage(List.of("menu:eval"), false));
        assertEquals("/index.html", PermRules.fallbackPage(List.of(), true));
        // 一枚菜单权限都没有（比如只给了 chat:ask）：不跳，交给调用方回 403
        assertNull(PermRules.fallbackPage(List.of("chat:ask"), false));
    }
}