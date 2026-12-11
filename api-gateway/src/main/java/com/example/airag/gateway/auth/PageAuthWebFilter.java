package com.example.airag.gateway.auth;

import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/**
 * 页面级拦截，两道门：
 * <ol>
 *   <li>没登录 → 302 到登录页（而不是"页面打开了、接口全 401"）；</li>
 *   <li>登录了但没有这个页面的菜单权限 → 跳到他第一个有权限的页面。</li>
 * </ol>
 * 静态页由网关自己托管，走不到 GlobalFilter（那套只对路由生效），
 * 所以页面这道门必须用 WebFilter 拦，不能省。
 * <p>
 * 第二道门是"访客不该看见知识管理和运营评测"这件事的服务端一半：
 * 前端把导航项藏起来只是体验，直接敲 URL 也进不去才算真的挡住。
 */
@Component
public class PageAuthWebFilter implements WebFilter, Ordered {

    private final TokenVerifier verifier;
    private final PermCache perms;
    private final String cookieAccess;
    private final boolean enabled;

    public PageAuthWebFilter(TokenVerifier verifier, PermCache perms, Environment env) {
        this.verifier = verifier;
        this.perms = perms;
        this.cookieAccess = env.getProperty("app.auth.cookie-access", "airag_at");
        this.enabled = env.getProperty("app.auth.enabled", Boolean.class, true);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        String path = request.getPath().value();
        if (!enabled || request.getMethod() != HttpMethod.GET || !PermRules.isProtectedPage(path)) {
            return chain.filter(exchange);
        }

        HttpCookie c = request.getCookies().getFirst(cookieAccess);
        TokenVerifier.Actor actor = verifier.verify(c == null ? null : c.getValue());
        if (actor == null) {
            return redirect(exchange, "/login.html?next=" + enc(path.equals("/") ? "/index.html" : path));
        }

        String need = PermRules.pagePerm(path);
        if (need == null || actor.roles().contains("admin")) {
            return chain.filter(exchange);
        }
        return perms.permsOf(actor.roles()).flatMap(set -> {
            if (set.contains(need)) return chain.filter(exchange);
            String to = PermRules.fallbackPage(set, false);
            if (to != null) return redirect(exchange, to);
            return forbidden(exchange, need);
        });
    }

    private Mono<Void> redirect(ServerWebExchange exchange, String location) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.SEE_OTHER);
        response.getHeaders().setLocation(URI.create(location));
        response.getHeaders().setContentType(MediaType.TEXT_PLAIN);
        DataBuffer empty = response.bufferFactory().wrap(new byte[0]);
        return response.writeWith(Mono.just(empty));
    }

    private Mono<Void> forbidden(ServerWebExchange exchange, String need) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.FORBIDDEN);
        response.getHeaders().setContentType(new MediaType(MediaType.TEXT_HTML, StandardCharsets.UTF_8));
        String html = "<!DOCTYPE html><meta charset=\"utf-8\"><title>无权访问</title>"
                + "<div style=\"font:15px/1.8 system-ui;padding:60px;color:#1f2937\">"
                + "<h2 style=\"margin:0 0 8px\">没有可访问的页面</h2>"
                + "<p style=\"color:#6b7280\">当前账号缺少菜单权限（" + need + "），请联系管理员分配角色。</p>"
                + "<p><a href=\"/login.html\" style=\"color:#2563eb\">换个账号登录</a></p></div>";
        return response.writeWith(Mono.just(response.bufferFactory()
                .wrap(html.getBytes(StandardCharsets.UTF_8))));
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    @Override
    public int getOrder() {
        return -60;
    }
}